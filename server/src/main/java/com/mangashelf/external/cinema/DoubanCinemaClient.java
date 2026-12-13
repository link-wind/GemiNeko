package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;
import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.MangaShelfProperties;
import com.mangashelf.config.ProviderResilienceGuard;
import com.mangashelf.config.ProviderUnavailableException;
import com.mangashelf.external.provider.CoverCacheService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 豆瓣电影/剧集公开发现与海报下载客户端：
 * - 使用 {@link BoundedBodyHandler} 保证端到端读超时与体积上限，完整纳入 {@link ProviderResilienceGuard}（桶 {@code douban}）；
 * - 海报下载透传 {@link ProviderUnavailableException}，避免并发满载时被 {@link CoverCacheService} 误写入 60s 负缓存。
 */
@Component
public class DoubanCinemaClient {

    static final String PROVIDER_KEY = "douban";
    private static final String DEFAULT_BASE_URL = "https://movie.douban.com";
    private static final String UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final int MAX_JSON_BYTES = 1024 * 1024;
    private static final int MAX_IMAGE_BYTES = 5 * 1024 * 1024;

    public record RawSubject(
            String id,
            String title,
            String rate,
            String cover,
            String url,
            String episodesInfo,
            boolean isNew) {
    }

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final ProviderResilienceGuard resilience;
    private final String baseUrl;
    private final boolean proxyConfigured;

    @Autowired
    public DoubanCinemaClient(ExternalHttpClients httpClients,
                              MangaShelfProperties props,
                              ObjectMapper objectMapper,
                              ObjectProvider<ProviderResilienceGuard> resilienceProvider) {
        this(httpClients.optionalHttpProxy(props.effectiveCinema().doubanProxy(), TIMEOUT, HttpClient.Redirect.NEVER),
                objectMapper,
                resilienceProvider == null ? null : resilienceProvider.getIfAvailable(),
                DEFAULT_BASE_URL,
                props.effectiveCinema().doubanProxy() != null && !props.effectiveCinema().doubanProxy().isBlank());
    }

    DoubanCinemaClient(HttpClient httpClient,
                       ObjectMapper objectMapper,
                       ProviderResilienceGuard resilience,
                       String baseUrl) {
        this(httpClient, objectMapper, resilience, baseUrl, false);
    }

    DoubanCinemaClient(HttpClient httpClient,
                       ObjectMapper objectMapper,
                       ProviderResilienceGuard resilience,
                       String baseUrl,
                       boolean proxyConfigured) {
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
        this.resilience = resilience;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.proxyConfigured = proxyConfigured;
    }

    public boolean hasProxy() {
        return proxyConfigured;
    }

    public List<String> fetchTags(String type) {
        URI uri = URI.create(baseUrl + "/j/search_tags?type=" + type + "&source=index");
        String referer = "tv".equals(type) ? baseUrl + "/tv/" : baseUrl + "/explore";
        JsonNode root = fetchJson("tags", uri, referer);
        List<String> out = new ArrayList<>();
        JsonNode tags = root.path("tags");
        if (tags.isArray()) {
            for (JsonNode t : tags) {
                String val = t.asText("").trim();
                if (!val.isEmpty()) {
                    out.add(val);
                }
            }
        }
        return List.copyOf(out);
    }

    public List<RawSubject> fetchSubjects(String type, String tag, String sort, int pageStart, int pageLimit) {
        String encodedTag = URLEncoder.encode(tag, StandardCharsets.UTF_8);
        URI uri = URI.create(baseUrl + "/j/search_subjects?type=" + type
                + "&tag=" + encodedTag
                + "&sort=" + sort
                + "&page_limit=" + pageLimit
                + "&page_start=" + pageStart);
        String referer = "tv".equals(type) ? baseUrl + "/tv/" : baseUrl + "/explore";
        JsonNode root = fetchJson("discover", uri, referer);
        List<RawSubject> out = new ArrayList<>();
        JsonNode subjects = root.path("subjects");
        if (subjects.isArray()) {
            for (JsonNode s : subjects) {
                String id = s.path("id").asText("").trim();
                String title = s.path("title").asText("").trim();
                if (id.isEmpty() || title.isEmpty()) {
                    continue;
                }
                out.add(new RawSubject(
                        id,
                        title,
                        s.path("rate").asText("").trim(),
                        s.path("cover").asText("").trim(),
                        s.path("url").asText("").trim(),
                        s.path("episodes_info").asText("").trim(),
                        s.path("is_new").asBoolean(false)));
            }
        }
        return List.copyOf(out);
    }

    public CoverCacheService.CoverData downloadPoster(URI validatedUri) {
        HttpRequest req = HttpRequest.newBuilder(validatedUri)
                .timeout(TIMEOUT)
                .header("User-Agent", UA)
                .header("Referer", DEFAULT_BASE_URL + "/")
                .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                .GET()
                .build();
        try {
            HttpResponse<byte[]> resp = resilience != null
                    ? resilience.executeHttp(PROVIDER_KEY, "poster",
                            () -> httpClient.send(req, BoundedBodyHandler.ofMaxBytes(MAX_IMAGE_BYTES, "5 MiB")))
                    : httpClient.send(req, BoundedBodyHandler.ofMaxBytes(MAX_IMAGE_BYTES, "5 MiB"));
            if (resp.statusCode() != 200) {
                return null;
            }
            String ct = resp.headers().firstValue("content-type").orElse("image/jpeg");
            String mediaType = ct.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if (!mediaType.startsWith("image/")) {
                return null;
            }
            byte[] bytes = resp.body();
            return (bytes == null || bytes.length == 0) ? null : new CoverCacheService.CoverData(bytes, mediaType);
        } catch (ProviderUnavailableException e) {
            // 透传给 CoverCacheService 以跳过 60s 负缓存
            throw e;
        } catch (Exception e) {
            return null;
        }
    }

    private JsonNode fetchJson(String operation, URI uri, String referer) {
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(TIMEOUT)
                .header("User-Agent", UA)
                .header("Referer", referer)
                .header("Accept", "application/json, text/plain, */*")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .GET()
                .build();
        ProviderResilienceGuard.CheckedSupplier<JsonNode> task = () -> {
            HttpResponse<byte[]> resp = httpClient.send(req, BoundedBodyHandler.ofMaxBytes(MAX_JSON_BYTES, "1 MiB"));
            int status = resp.statusCode();
            if (status == 302 || status == 403 || status == 418 || status == 429) {
                throw new IOException("豆瓣触发临时限流（HTTP " + status + "），请稍后重试或切换 TMDB / 片源片库");
            }
            if (status != 200) {
                throw new IOException("豆瓣接口返回 HTTP " + status);
            }
            JsonNode root;
            try {
                root = objectMapper.readTree(resp.body());
            } catch (Exception e) {
                throw new IOException("豆瓣接口返回了非 JSON 响应");
            }
            if (root == null || !root.isObject()) {
                throw new IOException("豆瓣接口返回了非预期结构");
            }
            return root;
        };
        try {
            return resilience != null
                    ? resilience.execute(PROVIDER_KEY, operation, TIMEOUT, task)
                    : task.get();
        } catch (ProviderUnavailableException e) {
            throw new ApiException(503, "DOUBAN_UNAVAILABLE", "豆瓣上游暂时熔断或并发已满，请稍后重试。");
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(503, "DOUBAN_UNAVAILABLE", "豆瓣接口请求失败：" + MacCmsClient.safeErrorSummary(e));
        }
    }
}
