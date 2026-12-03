package com.mangashelf.external.provider;

import com.mangashelf.config.ApiException;
import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.ProviderResilienceGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 轻量播放直链同步快解器：
 * 1. 本身即 .m3u8/.mp4 的剧集地址（量子资源等）：零网络开销直接返回；
 * 2. 标准 MacCMS 播放页（player_aaaa encrypt=0/1/2，如 7sefun 七色B线）：
 *    在 API 层直接通过 Java HttpClient 解码并单跳 HEAD 取 302 Location，省去 Outbox/MQ/Python 进程开销；
 * 3. 非直链或复杂加密播放器：返回 empty，交由现有异步 Worker + Playwright 嗅探处理。
 */
@Component
public class FastPlaybackResolver {

    private static final Logger log = LoggerFactory.getLogger(FastPlaybackResolver.class);
    public static final Duration FAST_TIMEOUT = Duration.ofSeconds(6);
    static final Duration MIN_UPSTREAM_FAILURE_WINDOW = Duration.ofSeconds(2);
    private static final Duration RETRY_DELAY = Duration.ofMillis(250);
    private static final String DEFAULT_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36";

    private static final Pattern VIDEO_EXT = Pattern.compile("\\.(m3u8|mp4)(\\?|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PLAYER_AAAA = Pattern.compile(
            "player_aaaa\\s*=\\s*(\\{.*?\\})\\s*</script>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpClient noRedirectClient;
    private final HttpClient pageClient;

    public record ResolvedMedia(String playUrl, String playKind) {}

    @Autowired
    public FastPlaybackResolver(ExternalHttpClients httpClients) {
        this(httpClients.client(FAST_TIMEOUT, HttpClient.Redirect.NEVER),
                httpClients.client(FAST_TIMEOUT, HttpClient.Redirect.NORMAL));
    }

    FastPlaybackResolver(HttpClient noRedirectClient, HttpClient pageClient) {
        this.noRedirectClient = noRedirectClient;
        this.pageClient = pageClient;
    }

    /** 若地址本身即为 http(s) 的 .m3u8 / .mp4 直链，返回 "hls" 或 "mp4"，否则返回 null。 */
    public static String directVideoKind(String url) {
        if (url == null || url.isBlank()) return null;
        String trimmed = url.trim();
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return null;
        String noQuery = trimmed.split("\\?", 2)[0];
        if (!VIDEO_EXT.matcher(noQuery).find()) return null;
        return noQuery.toLowerCase().contains(".m3u8") ? "hls" : "mp4";
    }

    /** 从 MacCMS 播放页 HTML 中提取并解码 player_aaaa.url。 */
    static String extractMacCmsPlayerUrl(String html) {
        if (html == null || html.isBlank()) return null;
        Matcher m = PLAYER_AAAA.matcher(html);
        if (!m.find()) return null;
        try {
            JsonNode node = MAPPER.readTree(m.group(1));
            String raw = node.path("url").asText("").trim();
            if (raw.isEmpty()) return null;
            int encrypt = node.path("encrypt").asInt(0);
            if (encrypt == 2) {
                byte[] decoded = Base64.getDecoder().decode(raw);
                raw = URLDecoder.decode(new String(decoded, StandardCharsets.UTF_8), StandardCharsets.UTF_8);
            } else if (encrypt == 1) {
                raw = URLDecoder.decode(raw, StandardCharsets.UTF_8);
            }
            return raw.trim().isEmpty() ? null : raw.trim();
        } catch (Exception e) {
            return null;
        }
    }

    /** 尝试纯 HTTP 同步解码 MacCMS 播放页，仅在命中真实视频直链时返回。 */
    Optional<ResolvedMedia> tryResolveMacCms(String episodeUrl, String referer, String cookie) {
        return tryResolveMacCms(episodeUrl, referer, cookie, System.nanoTime() + FAST_TIMEOUT.toNanos(),
                null, null);
    }

    public static String providerKey(String episodeUrl) {
        try {
            String host = episodeUrl == null ? null : URI.create(episodeUrl).getHost();
            return "playback:" + (host == null ? "unknown" : host.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return "playback:unknown";
        }
    }

    public Optional<ResolvedMedia> tryResolveMacCms(String episodeUrl, String referer, String cookie,
                                                    long deadlineNanos, ProviderResilienceGuard resilience,
                                                    String providerKey) {
        long remainingAtStart = deadlineNanos - System.nanoTime();
        if (episodeUrl == null || episodeUrl.isBlank() || remainingAtStart <= 0) {
            return Optional.empty();
        }
        String direct = directVideoKind(episodeUrl);
        if (direct != null) {
            return Optional.of(new ResolvedMedia(episodeUrl.trim(), direct));
        }

        HttpRequest.Builder request;
        try {
            request = HttpRequest.newBuilder(URI.create(episodeUrl)).header("User-Agent", DEFAULT_UA).GET();
            if (referer != null && !referer.isBlank()) request.header("Referer", referer);
            if (cookie != null && !cookie.isBlank()) request.header("Cookie", cookie);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }

        try {
            if (resilience == null) {
                return resolvePage(request, deadlineNanos, remainingAtStart);
            }
            return resilience.execute(providerKey, "fast_resolve", Duration.ZERO,
                    () -> resolvePage(request, deadlineNanos, remainingAtStart));
        } catch (ProviderResilienceGuard.CallerBudgetExceededException | ApiException | IOException e) {
            log.debug("播放快解回落异步处理（{}）", e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("播放快解失败", e);
        }
        return Optional.empty();
    }

    private Optional<ResolvedMedia> resolvePage(HttpRequest.Builder request, long deadline,
                                                long remainingAtStart)
            throws IOException, InterruptedException, ProviderResilienceGuard.CallerBudgetExceededException {
        var response = fetchPage(request, deadline, remainingAtStart);
        checkPageStatus(response.statusCode());
        if (response.statusCode() != 200) return Optional.empty();

        String decoded = extractMacCmsPlayerUrl(response.body());
        String kind = directVideoKind(decoded);
        if (kind == null) return Optional.empty();

        String finalUrl = probeSingleRedirect(decoded, deadline, remainingAtStart);
        String finalKind = directVideoKind(finalUrl);
        return Optional.of(new ResolvedMedia(finalUrl, finalKind != null ? finalKind : kind));
    }

    private HttpResponse<String> fetchPage(HttpRequest.Builder request, long deadline,
                                           long remainingAtStart)
            throws IOException, InterruptedException, ProviderResilienceGuard.CallerBudgetExceededException {
        try {
            return sendWithinBudget(pageClient, request, HttpResponse.BodyHandlers.ofString(),
                    deadline, remainingAtStart);
        } catch (IOException e) {
            if (deadline - System.nanoTime() <= RETRY_DELAY.toNanos()) throw e;
            Thread.sleep(RETRY_DELAY);
            return sendWithinBudget(pageClient, request, HttpResponse.BodyHandlers.ofString(),
                    deadline, remainingAtStart);
        }
    }

    private static void checkPageStatus(int statusCode) throws IOException {
        if (statusCode == 429 || statusCode >= 500) {
            throw new IOException("播放快解上游 HTTP " + statusCode);
        }
        if (statusCode >= 400) {
            throw new ApiException(statusCode, "UPSTREAM_HTTP_" + statusCode,
                    "播放快解上游返回 HTTP " + statusCode);
        }
    }

    private static void checkUpstreamStatus(int statusCode) throws IOException {
        if (statusCode == 429 || statusCode >= 500) {
            throw new IOException("播放快解上游 HTTP " + statusCode);
        }
    }

    /** 发一次不跟随重定向的 HEAD 请求，若 301/302 Location 仍是视频地址则返回该直链。 */
    private String probeSingleRedirect(String url, long deadline, long remainingAtStart)
            throws IOException, InterruptedException, ProviderResilienceGuard.CallerBudgetExceededException {
        try {
            URI base = URI.create(url);
            var request = HttpRequest.newBuilder(base)
                    .header("User-Agent", DEFAULT_UA)
                    .method("HEAD", HttpRequest.BodyPublishers.noBody());
            HttpResponse<Void> resp = sendWithinBudget(
                    noRedirectClient, request, HttpResponse.BodyHandlers.discarding(),
                    deadline, remainingAtStart);
            int code = resp.statusCode();
            checkUpstreamStatus(code);
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = resp.headers().firstValue("Location").orElse("");
                if (!loc.isBlank()) {
                    String resolved = base.resolve(loc.trim()).toString();
                    if (directVideoKind(resolved) != null) {
                        return resolved;
                    }
                }
            }
        } catch (IllegalArgumentException ignored) {
            // 无效的跳转地址无法替换原直链
        }
        return url;
    }

    private static <T> HttpResponse<T> sendWithinBudget(HttpClient client, HttpRequest.Builder request,
                                                       HttpResponse.BodyHandler<T> body, long deadline,
                                                       long remainingAtStart)
            throws IOException, InterruptedException, ProviderResilienceGuard.CallerBudgetExceededException {
        long attemptStart = System.nanoTime();
        long remaining = deadline - attemptStart;
        if (remaining <= 0) {
            throw new ProviderResilienceGuard.CallerBudgetExceededException("同步播放快解剩余总预算已耗尽");
        }
        var response = client.sendAsync(request.timeout(Duration.ofNanos(remaining)).build(), body);
        try {
            return response.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            response.cancel(true);
            throw classifyTimeout(attemptStart, remainingAtStart);
        } catch (InterruptedException e) {
            response.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof HttpTimeoutException) {
                throw classifyTimeout(attemptStart, remainingAtStart);
            }
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException("播放快解请求失败", e.getCause());
        }
    }

    private static IOException classifyTimeout(long attemptStart, long remainingAtStart)
            throws ProviderResilienceGuard.CallerBudgetExceededException {
        long waited = System.nanoTime() - attemptStart;
        long minUpstream = MIN_UPSTREAM_FAILURE_WINDOW.toNanos();
        if (remainingAtStart < minUpstream || waited < minUpstream) {
            throw new ProviderResilienceGuard.CallerBudgetExceededException("同步播放快解调用方剩余预算不足");
        }
        return new HttpTimeoutException("同步播放快解已超时");
    }
}
