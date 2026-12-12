package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;
import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.MangaShelfProperties;
import com.mangashelf.config.ProviderResilienceGuard;
import com.mangashelf.config.ProviderUnavailableException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 受控 .m3u8 广告切片清洗代理服务（影视专区 Phase 2）：
 * - 主清单严格绑定数据库已启用片源的 (sourceKey, vodId, line, ep)，严禁开放任意 URL 代理；
 * - Master 多码率子清单签发短时效、限深度、绑定 includeAdult 标记的 HMAC-SHA256 Token，且签发前校验公网安全；
 * - 零视频分片中转：仅拉取并清洗 ≤ 2 MiB 的 .m3u8 文本，分片与密钥均绝对化由浏览器直连 CDN；
 * - 全链路防 SSRF（Redirect.NEVER + 最多 2 跳公网校验）+ 独立断路桶 cinema:hls:{sourceKey}（上游非 429 4xx 不误触发熔断）。
 */
@Service
public class CinemaHlsProxyService {

    private static final String UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final int MAX_REDIRECTS = 2;
    private static final int MAX_PLAYLIST_BYTES = 2 * 1024 * 1024;

    public record PlaylistResponse(
            String content,
            int removedSegments,
            int removedDurationSec,
            String filterState) {
    }

    private record FetchedPlaylist(URI finalUri, String body) {
    }

    private final CinemaAggregationService aggregation;
    private final CinemaSourceRepository sourceRepo;
    private final CinemaUriValidator uriValidator;
    private final HlsTokenSigner tokenSigner;
    private final HttpClient httpClient;
    private final ProviderResilienceGuard resilience;
    private final Duration fetchTimeout;

    @Autowired
    public CinemaHlsProxyService(CinemaAggregationService aggregation,
                                 CinemaSourceRepository sourceRepo,
                                 CinemaUriValidator uriValidator,
                                 HlsTokenSigner tokenSigner,
                                 ExternalHttpClients httpClients,
                                 MangaShelfProperties props,
                                 ObjectProvider<ProviderResilienceGuard> resilienceProvider) {
        this(aggregation, sourceRepo, uriValidator, tokenSigner, httpClients,
                Duration.ofMillis(Math.min(Math.max(props.effectiveCinema().effectiveSourceTimeoutMs(), 2000), 6000)),
                resilienceProvider == null ? null : resilienceProvider.getIfAvailable());
    }

    CinemaHlsProxyService(CinemaAggregationService aggregation,
                          CinemaSourceRepository sourceRepo,
                          CinemaUriValidator uriValidator,
                          HlsTokenSigner tokenSigner,
                          ExternalHttpClients httpClients,
                          Duration fetchTimeout,
                          ProviderResilienceGuard resilience) {
        this.aggregation = aggregation;
        this.sourceRepo = sourceRepo;
        this.uriValidator = uriValidator;
        this.tokenSigner = tokenSigner;
        this.fetchTimeout = fetchTimeout;
        this.httpClient = httpClients.client(fetchTimeout, HttpClient.Redirect.NEVER);
        this.resilience = resilience;
    }

    public PlaylistResponse fetchEpisodePlaylist(String sourceKey,
                                                 String vodId,
                                                 int line,
                                                 int ep,
                                                 boolean adFilter,
                                                 boolean includeAdult) {
        if (line < 0 || ep < 0) {
            throw new ApiException(400, "INVALID_ARGUMENT", "线路或剧集索引不能为负数。");
        }
        MacCmsClient.VodDetail detail = aggregation.detail(sourceKey, vodId, includeAdult);
        List<MacCmsClient.PlayLine> lines = detail.playLines();
        if (lines == null || line >= lines.size()) {
            throw new ApiException(404, "LINE_NOT_FOUND", "指定线路不存在。");
        }
        List<MacCmsClient.PlayEpisode> episodes = lines.get(line).episodes();
        if (episodes == null || ep >= episodes.size()) {
            throw new ApiException(404, "EPISODE_NOT_FOUND", "指定剧集不存在。");
        }
        MacCmsClient.PlayEpisode episode = episodes.get(ep);
        if (!"hls".equalsIgnoreCase(episode.kind())) {
            throw new ApiException(400, "NOT_HLS_STREAM", "该剧集不是 HLS (.m3u8) 流，无法经清单代理播放。");
        }
        return fetchAndClean(detail.sourceKey(), episode.url(), adFilter, includeAdult, 0);
    }

    public PlaylistResponse fetchVariantPlaylist(String token) {
        HlsTokenSigner.TokenPayload payload = tokenSigner.verify(token);
        CinemaSource source = sourceRepo.findBySourceKey(payload.s())
                .filter(CinemaSource::enabled)
                .filter(s -> !s.isAdult() || payload.ia())
                .orElseThrow(() -> new ApiException(404, "SOURCE_NOT_FOUND", "片源不存在或已禁用。"));
        return fetchAndClean(source.sourceKey(), payload.u(), payload.a(), payload.ia(), payload.d());
    }

    PlaylistResponse fetchAndClean(String sourceKey, String rawUrl, boolean adFilter, boolean includeAdult, int currentDepth) {
        URI startUri = uriValidator.parseAndValidate(rawUrl, "playlistUrl");
        FetchedPlaylist fetched = fetchPlaylistWithGuards(sourceKey, startUri);

        HlsPlaylistCleaner.CleanResult result = HlsPlaylistCleaner.clean(
                fetched.body(),
                fetched.finalUri(),
                adFilter,
                variantUri -> {
                    if (!uriValidator.isSafe(variantUri)) {
                        return null;
                    }
                    int nextDepth = currentDepth + 1;
                    if (nextDepth > HlsTokenSigner.MAX_DEPTH) {
                        return variantUri.toString();
                    }
                    String signed = tokenSigner.sign(sourceKey, variantUri.toString(), adFilter, includeAdult, nextDepth);
                    return "/api/v1/cinema/hls/variant?token=" + URLEncoder.encode(signed, StandardCharsets.UTF_8);
                });

        String filterState = !adFilter ? "off" : (result.guardAborted() ? "aborted" : "on");
        int removedDurSec = (int) Math.round(result.removedDurationSec());
        return new PlaylistResponse(result.playlist(), result.removedSegments(), removedDurSec, filterState);
    }

    private FetchedPlaylist fetchPlaylistWithGuards(String sourceKey, URI initialUri) {
        String bucket = "cinema:hls:" + sourceKey;
        ProviderResilienceGuard.CheckedSupplier<FetchedPlaylist> action = () -> doFetchPlaylist(initialUri);
        try {
            if (resilience != null) {
                return resilience.execute(bucket, "hls-playlist", action);
            }
            return action.get();
        } catch (ProviderUnavailableException e) {
            throw new ApiException(503, "HLS_UPSTREAM_UNAVAILABLE", "片源清单上游暂不可用，请切换直连或其他片源。");
        } catch (ApiException e) {
            throw e;
        } catch (HttpTimeoutException e) {
            throw new ApiException(504, "HLS_UPSTREAM_TIMEOUT", "拉取片源清单超时，请重试或切换直连。");
        } catch (Exception e) {
            throw new ApiException(502, "HLS_UPSTREAM_FAILED", "拉取片源清单失败，请切换直连或其他片源。");
        }
    }

    private FetchedPlaylist doFetchPlaylist(URI initialUri) throws Exception {
        long deadlineNanos = System.nanoTime() + fetchTimeout.toNanos();
        URI current = initialUri; // 已在入口完成防 SSRF 校验

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0) {
                throw new HttpTimeoutException("清单拉取超出总超时预算");
            }

            HttpRequest req = HttpRequest.newBuilder(current)
                    .timeout(Duration.ofMillis(remainingMs))
                    .header("User-Agent", UA)
                    .header("Accept", "application/vnd.apple.mpegurl, application/x-mpegURL, text/plain, */*")
                    .GET()
                    .build();

            HttpResponse<byte[]> resp = httpClient.send(
                    req, BoundedBodyHandler.ofMaxBytes(MAX_PLAYLIST_BYTES, "2 MiB"));
            int status = resp.statusCode();
            if (status >= 300 && status < 400) {
                String loc = resp.headers().firstValue("Location").orElse("");
                if (loc.isBlank() || hop == MAX_REDIRECTS) {
                    throw new IOException("清单重定向次数过多或缺少 Location");
                }
                URI next;
                try {
                    next = current.resolve(loc.trim());
                } catch (IllegalArgumentException e) {
                    throw new ApiException(502, "HLS_INVALID_REDIRECT", "片源清单返回了非法重定向地址。");
                }
                current = uriValidator.parseAndValidate(next.toString(), "redirectLocation");
                continue;
            }
            if (status == 404 || status == 410) {
                // 上游 404/410 不计为服务故障，避免公开端点被失效链接恶意打熔断
                throw new ApiException(404, "HLS_PLAYLIST_NOT_FOUND", "片源清单已失效或不存在，请切换线路或片源。");
            }
            if (status >= 400 && status < 500 && status != 429) {
                throw new ApiException(424, "HLS_UPSTREAM_REJECTED", "片源拒绝清单访问（HTTP " + status + "），请切换直连或片源。");
            }
            if (status < 200 || status >= 300) {
                throw new IOException("清单上游返回 HTTP " + status);
            }

            String text = new String(resp.body(), StandardCharsets.UTF_8);
            String trimmed = (!text.isEmpty() && text.charAt(0) == '\uFEFF') ? text.substring(1).trim() : text.trim();
            if (!trimmed.startsWith("#EXTM3U")) {
                throw new ApiException(502, "UPSTREAM_INVALID_PLAYLIST", "上游返回内容不是有效的 HLS (.m3u8) 清单。");
            }
            return new FetchedPlaylist(current, text);
        }
        throw new IOException("清单重定向超出上限");
    }
}
