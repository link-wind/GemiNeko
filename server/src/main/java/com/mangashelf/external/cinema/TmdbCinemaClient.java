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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * TMDB v3 REST 客户端（可选通道）：
 * - 兼容 v4 Read Access Token（含 '.'，走 Authorization: Bearer）与 v3 API Key（走 api_key 查询参数）；
 * - 严格遵守 DESIGN 第 19 节：出站调用前与异常冒泡到 {@link ProviderResilienceGuard} 日志前均剥离原始 URI 与凭据；
 * - 使用 {@link BoundedBodyHandler} 覆盖完整响应体读超时与上限，海报下载透传 {@link ProviderUnavailableException}。
 */
@Component
public class TmdbCinemaClient {

    private static final Set<String> ALLOWED_IMAGE_SIZES = Set.of("w500", "w1280");
    static final String PROVIDER_KEY = "tmdb";
    private static final String DEFAULT_API_BASE = "https://api.themoviedb.org/3";
    private static final String DEFAULT_IMAGE_ROOT = "https://image.tmdb.org/t/p";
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
            String backdropPath,
            List<Integer> genreIds) {
    }

    public record RawTmdbDetail(
            long id, String title, String originalTitle, String tagline, String overview, String releaseDate,
            double voteAverage, int voteCount, String posterPath, String backdropPath,
            int runtimeMinutes, int seasonCount, int episodeCount, String status, List<String> countries,
            List<Genre> genres, List<String> directors, List<String> cast, List<RawTmdbItem> recommendations) {
    }

    public record RawTmdbPage(int page, int totalPages, int totalResults, List<RawTmdbItem> items) {
    }

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final ProviderResilienceGuard resilience;
    private final String apiKey;
    private final String apiBase;
    private final String imageRoot;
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
                DEFAULT_IMAGE_ROOT,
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
        this.imageRoot = imageBase.replaceFirst("/$", "").replaceFirst("/w500$", "");
        this.proxyConfigured = proxyConfigured;
    }

    public boolean isConfigured() {
        return !apiKey.isBlank();
    }

    public boolean hasProxy() {
        return proxyConfigured;
    }

    public URI resolvePosterUri(String validatedPath) {
        return resolvePosterUri(validatedPath, "w500");
    }

    public URI resolvePosterUri(String validatedPath, String validatedSize) {
        return URI.create(imageRoot + "/" + requireImageSize(validatedSize) + validatedPath);
    }

    static String requireImageSize(String size) {
        if (size == null || !ALLOWED_IMAGE_SIZES.contains(size)) {
            throw new ApiException(400, "INVALID_IMAGE_SIZE", "size 仅支持 w500 或 w1280。");
        }
        return size;
    }

    public List<Genre> fetchGenres(String type) {
        requireConfigured();
        JsonNode root = fetchApiJson("genres", "/genre/" + type + "/list", "language=zh-CN");
        return parseGenres(root.path("genres"));
    }

    private static List<Genre> parseGenres(JsonNode genres) {
        List<Genre> out = new ArrayList<>();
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
        List<RawTmdbItem> items = parseItems(type, root.path("results"), Integer.MAX_VALUE);
        int curPage = Math.max(1, root.path("page").asInt(page));
        int totalPages = Math.max(1, Math.min(500, root.path("total_pages").asInt(1)));
        int totalResults = Math.max(items.size(), root.path("total_results").asInt(items.size()));
        return new RawTmdbPage(curPage, totalPages, totalResults, items);
    }

    public RawTmdbDetail fetchDetail(String type, long tmdbId) {
        requireConfigured();
        JsonNode root = fetchApiJson("detail", "/" + type + "/" + tmdbId,
                "language=zh-CN&append_to_response=credits,recommendations,similar");
        RawTmdbItem item = parseItem(type, root);
        if (item.id() != tmdbId || item.title().isBlank()) {
            throw new ApiException(503, "TMDB_UNAVAILABLE", "TMDB 影片详情数据不完整。");
        }
        boolean tv = "tv".equals(type);
        JsonNode credits = root.path("credits");
        List<String> directors = tv ? names(root.path("created_by"), 4, Set.of()) : List.of();
        if (directors.isEmpty()) {
            directors = names(credits.path("crew"), 4,
                    tv ? Set.of("Director", "Executive Producer") : Set.of("Director"));
        }
        List<String> countries = names(root.path("production_countries"), 4, Set.of());
        if (countries.isEmpty()) {
            countries = names(root.path("origin_country"), 4, Set.of());
        }
        List<RawTmdbItem> recommendations = mergeRecommendations(
                type, tmdbId,
                root.path("recommendations").path("results"),
                root.path("similar").path("results"),
                14);
        return new RawTmdbDetail(item.id(), item.title(), item.originalTitle(), root.path("tagline").asText("").trim(),
                item.overview(), item.releaseDate(), item.voteAverage(), root.path("vote_count").asInt(0),
                item.posterPath(), item.backdropPath(), runtime(root, tv),
                tv ? root.path("number_of_seasons").asInt(0) : 0,
                tv ? root.path("number_of_episodes").asInt(0) : 0,
                statusLabel(root.path("status").asText("").trim()), countries, parseGenres(root.path("genres")),
                directors, names(credits.path("cast"), 10, Set.of()),
                recommendations);
    }

    private static List<RawTmdbItem> mergeRecommendations(
            String type, long selfId, JsonNode primary, JsonNode secondary, int limit) {
        List<RawTmdbItem> merged = new ArrayList<>(limit);
        java.util.Set<Long> seen = new java.util.HashSet<>();
        seen.add(selfId);
        for (JsonNode source : List.of(primary, secondary)) {
            if (!source.isArray()) continue;
            for (JsonNode row : source) {
                RawTmdbItem item = parseItem(type, row);
                if (item.id() > 0 && !item.title().isBlank() && seen.add(item.id())) {
                    merged.add(item);
                    if (merged.size() == limit) {
                        return List.copyOf(merged);
                    }
                }
            }
        }
        return List.copyOf(merged);
    }

    private static int runtime(JsonNode root, boolean tv) {
        if (!tv) return Math.max(0, root.path("runtime").asInt(0));
        for (JsonNode minutes : root.path("episode_run_time")) {
            if (minutes.asInt(0) > 0) return minutes.asInt(0);
        }
        return Math.max(0, root.path("last_episode_to_air").path("runtime").asInt(0));
    }

    private static String statusLabel(String status) {
        return switch (status) {
            case "Released" -> "已上映";
            case "Returning Series" -> "连载中";
            case "Ended" -> "已完结";
            case "In Production" -> "制作中";
            case "Post Production" -> "后期制作中";
            case "Planned" -> "筹备中";
            case "Canceled" -> "已取消";
            case "Pilot" -> "试播";
            case "Rumored" -> "传闻";
            default -> status;
        };
    }

    private static List<String> names(JsonNode rows, int limit, Set<String> jobs) {
        if (!rows.isArray()) return List.of();
        Set<String> names = new LinkedHashSet<>();
        for (JsonNode row : rows) {
            if (!jobs.isEmpty() && !jobs.contains(row.path("job").asText(""))) continue;
            String name = (row.isObject() ? row.path("name") : row).asText("").trim();
            if (!name.isEmpty()) names.add(name);
            if (names.size() == limit) break;
        }
        return List.copyOf(names);
    }

    private static List<RawTmdbItem> parseItems(String type, JsonNode results, int limit) {
        if (!results.isArray()) return List.of();
        List<RawTmdbItem> items = new ArrayList<>();
        for (JsonNode row : results) {
            RawTmdbItem item = parseItem(type, row);
            if (item.id() <= 0 || item.title().isBlank()) continue;
            items.add(item);
            if (items.size() == limit) break;
        }
        return List.copyOf(items);
    }

    private static RawTmdbItem parseItem(String type, JsonNode item) {
        boolean movie = "movie".equals(type);
        String title = item.path(movie ? "title" : "name").asText("").trim();
        String original = item.path(movie ? "original_title" : "original_name").asText("").trim();
        List<Integer> genreIds = new ArrayList<>();
        for (JsonNode genre : item.path("genre_ids")) {
            int id = genre.asInt(-1);
            if (id > 0) genreIds.add(id);
        }
        return new RawTmdbItem(item.path("id").asLong(-1), title.isEmpty() ? original : title, original,
                item.path("overview").asText("").trim(),
                item.path(movie ? "release_date" : "first_air_date").asText("").trim(),
                item.path("vote_average").asDouble(0.0),
                item.path("poster_path").asText("").trim(), item.path("backdrop_path").asText("").trim(),
                List.copyOf(genreIds));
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
            if (status == 404 && "detail".equals(operation)) {
                throw new ApiException(404, "TMDB_NOT_FOUND", "未找到对应的 TMDB 影视条目。");
            }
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
