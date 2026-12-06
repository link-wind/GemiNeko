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
 * TMDB v3 REST 客户端（可选通道）：
 * - 兼容 v4 Read Access Token（含 '.'，走 Authorization: Bearer）与 v3 API Key（走 api_key 查询参数）；
 * - 严格遵守 DESIGN 第 19 节：出站调用前与异常冒泡到 {@link ProviderResilienceGuard} 日志前均剥离原始 URI 与凭据；
 * - 使用 {@link BoundedBodyHandler} 覆盖完整响应体读超时与上限，海报下载透传 {@link ProviderUnavailableException}。
 */
@Component
public class TmdbCinemaClient {

    static final String PROVIDER_KEY = "tmdb";
    private static final String DEFAULT_API_BASE = "https://api.themoviedb.org/3";
    private static final String DEFAULT_IMAGE_BASE = "https://image.tmdb.org/t/p/w500";
    private static final String UA = "Mozilla/5.0 (compatible; GemiNeko/1.0)";
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final int MAX_JSON_BYTES = 2 * 1024 * 1024;
    private static final int MAX_IMAGE_BYTES = 5 * 1024 * 1024;

    public record Genre(int id, String name) {
    }

    public record RawTmdbItem(
            long id,
            String title,
            String originalTitle,
            String overview,
            String releaseDate,
            double voteAverage,
            String posterPath,
            List<Integer> genreIds) {
    }

    public record RawTmdbPage(int page, int totalPages, int totalResults, List<RawTmdbItem> items) {
    }

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final ProviderResilienceGuard resilience;
    private final String apiKey;
    private final String apiBase;
    private final String imageBase;
    private final boolean proxyConfigured;

    @Autowired
    public TmdbCinemaClient(ExternalHttpClients httpClients,
                            MangaShelfProperties props,
                            ObjectMapper objectMapper,
                            ObjectProvider<ProviderResilienceGuard> resilienceProvider) {
        this(httpClients.optionalHttpProxy(props.effectiveCinema().tmdbProxy(), TIMEOUT, HttpClient.Redirect.NEVER),
                objectMapper,
                resilienceProvider == null ? null : resilienceProvider.getIfAvailable(),
                props.effectiveCinema().tmdbApiKey(),
                DEFAULT_API_BASE,
                DEFAULT_IMAGE_BASE,
                props.effectiveCinema().tmdbProxy() != null && !props.effectiveCinema().tmdbProxy().isBlank());
    }

    TmdbCinemaClient(HttpClient httpClient,
                     ObjectMapper objectMapper,
                     ProviderResilienceGuard resilience,
                     String apiKey,
                     String apiBase,
                     String imageBase) {
        this(httpClient, objectMapper, resilience, apiKey, apiBase, imageBase, false);
    }

    TmdbCinemaClient(HttpClient httpClient,
                     ObjectMapper objectMapper,
                     ProviderResilienceGuard resilience,
                     String apiKey,
                     String apiBase,
                     String imageBase,
                     boolean proxyConfigured) {
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
        this.resilience = resilience;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.apiBase = apiBase.endsWith("/") ? apiBase.substring(0, apiBase.length() - 1) : apiBase;
        this.imageBase = imageBase.endsWith("/") ? imageBase.substring(0, imageBase.length() - 1) : imageBase;
        this.proxyConfigured = proxyConfigured;
    }

    public boolean isConfigured() {
        return !apiKey.isBlank();
    }

    public boolean hasProxy() {
        return proxyConfigured;
    }

    public URI resolvePosterUri(String validatedPath) {
        return URI.create(imageBase + validatedPath);
    }

    public List<Genre> fetchGenres(String type) {
        requireConfigured();
        JsonNode root = fetchApiJson("genres", "/genre/" + type + "/list", "language=zh-CN");
        List<Genre> out = new ArrayList<>();
        JsonNode genres = root.path("genres");
        if (genres.isArray()) {
            for (JsonNode g : genres) {
                int id = g.path("id").asInt(-1);
                String name = g.path("name").asText("").trim();
                if (id > 0 && !name.isEmpty()) {
                    out.add(new Genre(id, name));
                }
            }
        }
        return List.copyOf(out);
    }

    public RawTmdbPage fetchPage(String type, String feed, Integer genreId, Integer year, String sort, int page) {
        requireConfigured();
        String path;
        StringBuilder q = new StringBuilder("language=zh-CN&page=").append(page);

        boolean useDiscover = "discover".equals(feed) || genreId != null || year != null;
        if (useDiscover) {
            path = "/discover/" + type;
            String sortBy = switch (sort) {
                case "rating" -> "vote_average.desc";
                case "date" -> "movie".equals(type) ? "primary_release_date.desc" : "first_air_date.desc";
                default -> "popularity.desc";
            };
            q.append("&sort_by=").append(sortBy);
            if ("rating".equals(sort)) {
                q.append("&vote_count.gte=100");
            }
            if (genreId != null && genreId > 0) {
                q.append("&with_genres=").append(genreId);
            }
            if (year != null) {
                q.append("movie".equals(type) ? "&primary_release_year=" : "&first_air_date_year=").append(year);
            }
        } else {
            path = switch (feed) {
                case "now_playing", "on_the_air" ->
                        "movie".equals(type) ? "/movie/now_playing" : "/tv/on_the_air";
                case "top_rated" -> "/" + type + "/top_rated";
                default -> "/trending/" + type + "/week";
            };
        }

        JsonNode root = fetchApiJson("discover", path, q.toString());
        List<RawTmdbItem> items = new ArrayList<>();
        JsonNode results = root.path("results");
        if (results.isArray()) {
            for (JsonNode item : results) {
                long id = item.path("id").asLong(-1);
                String title = "movie".equals(type)
                        ? item.path("title").asText("").trim()
                        : item.path("name").asText("").trim();
                String originalTitle = "movie".equals(type)
                        ? item.path("original_title").asText("").trim()
                        : item.path("original_name").asText("").trim();
                if (title.isEmpty()) {
                    title = originalTitle;
                }
                if (id <= 0 || title.isEmpty()) {
                    continue;
                }
                String releaseDate = "movie".equals(type)
                        ? item.path("release_date").asText("").trim()
                        : item.path("first_air_date").asText("").trim();
                List<Integer> gids = new ArrayList<>();
                JsonNode gidNode = item.path("genre_ids");
                if (gidNode.isArray()) {
                    for (JsonNode gn : gidNode) {
                        int gid = gn.asInt(-1);
                        if (gid > 0) {
                            gids.add(gid);
                        }
                    }
                }
                items.add(new RawTmdbItem(
                        id,
                        title,
                        originalTitle,
                        item.path("overview").asText("").trim(),
                        releaseDate,
                        item.path("vote_average").asDouble(0.0),
                        item.path("poster_path").asText("").trim(),
                        List.copyOf(gids)));
            }
        }
        int curPage = Math.max(1, root.path("page").asInt(page));
        int totalPages = Math.max(1, Math.min(500, root.path("total_pages").asInt(1)));
        int totalResults = Math.max(items.size(), root.path("total_results").asInt(items.size()));
        return new RawTmdbPage(curPage, totalPages, totalResults, List.copyOf(items));
    }

    public CoverCacheService.CoverData downloadPoster(URI validatedUri) {
        HttpRequest req = HttpRequest.newBuilder(validatedUri)
                .timeout(TIMEOUT)
                .header("User-Agent", UA)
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
            throw e;
        } catch (Exception e) {
            return null;
        }
    }

    private void requireConfigured() {
        if (!isConfigured()) {
            throw new ApiException(503, "TMDB_NOT_CONFIGURED",
                    "未配置 MANGASHELF_TMDB_API_KEY，TMDB 片库通道未启用。");
        }
    }

    private JsonNode fetchApiJson(String operation, String path, String query) {
        HttpRequest req;
        try {
            boolean bearer = apiKey.contains(".");
            String fullUrl = apiBase + path + "?" + query
                    + (bearer ? "" : "&api_key=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8));
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(fullUrl))
                    .timeout(TIMEOUT)
                    .header("User-Agent", UA)
                    .header("Accept", "application/json")
                    .GET();
            if (bearer) {
                builder.header("Authorization", "Bearer " + apiKey);
            }
            req = builder.build();
        } catch (IllegalArgumentException e) {
            throw new ApiException(503, "TMDB_UNAVAILABLE", "TMDB 请求构造失败（" + path + "）。");
        }

        // 在进入 ProviderResilienceGuard 失败日志前强制剥离任何可能含 api_key 的异常消息（DESIGN 第 19 节）
        ProviderResilienceGuard.CheckedSupplier<JsonNode> task = () -> {
            HttpResponse<byte[]> resp;
            try {
                resp = httpClient.send(req, BoundedBodyHandler.ofMaxBytes(MAX_JSON_BYTES, "2 MiB"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("TMDB 请求被中断（" + path + "）");
            } catch (Exception e) {
                throw new IOException("TMDB 网络调用失败（" + path + "）：" + e.getClass().getSimpleName());
            }
            int status = resp.statusCode();
            if (status == 401 || status == 403) {
                throw new ApiException(503, "TMDB_AUTH_FAILED",
                        "TMDB 接口鉴权失败（HTTP " + status + "），请检查服务端配置。");
            }
            if (status != 200) {
                throw new IOException("TMDB 接口返回 HTTP " + status + "（" + path + "）");
            }
            JsonNode root;
            try {
                root = objectMapper.readTree(resp.body());
            } catch (Exception e) {
                throw new IOException("TMDB 返回了非 JSON 响应（" + path + "）");
            }
            if (root == null || !root.isObject()) {
                throw new IOException("TMDB 返回了非预期响应结构（" + path + "）");
            }
            return root;
        };

        try {
            return resilience != null
                    ? resilience.execute(PROVIDER_KEY, operation, TIMEOUT, task)
                    : task.get();
        } catch (ProviderUnavailableException e) {
            throw new ApiException(503, "TMDB_UNAVAILABLE", "TMDB 上游暂时熔断或并发已满，请稍后重试。");
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(503, "TMDB_UNAVAILABLE",
                    "TMDB 接口请求失败（" + path + "）：" + e.getClass().getSimpleName());
        }
    }
}
