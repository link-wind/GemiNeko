package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;
import com.mangashelf.external.provider.BoundedTtlCache;
import com.mangashelf.external.provider.CoverCacheService;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 可选 TMDB 全球片库发现与固定域名单段路径海报代理服务：
 * - 先校验单段路径白名单，命中磁盘缓存零 DNS；
 * - 回源阶段在直连模式校验公网防 SSRF，配置代理时直接经代理访问硬编码域名 image.tmdb.org。
 */
@Service
public class TmdbCinemaService {

    private static final long GENRES_TTL_MS = Duration.ofHours(24).toMillis();
    private static final long CONTENT_TTL_MS = Duration.ofMinutes(30).toMillis();
    private static final Set<String> ALLOWED_TYPES = Set.of("movie", "tv");
    private static final Set<String> ALLOWED_FEEDS = Set.of("trending", "now_playing", "on_the_air", "top_rated", "discover");
    private static final Set<String> ALLOWED_SORTS = Set.of("popularity", "rating", "date");
    private static final Pattern POSTER_PATH_PATTERN = Pattern.compile("^/[A-Za-z0-9_-]+\\.(jpg|jpeg|png|webp)$");

    public record TmdbItem(
            long tmdbId,
            String title,
            String originalTitle,
            String overview,
            String releaseDate,
            String year,
            String rate,
            String coverProxyUrl,
            String backdropProxyUrl,
            List<Integer> genreIds) {
    }

    public record TmdbDetail(
            long tmdbId, String type, String title, String originalTitle, String tagline, String overview,
            String releaseDate, String year, String rate, int voteCount, int runtimeMinutes,
            int seasonCount, int episodeCount, String status, List<String> countries,
            List<TmdbCinemaClient.Genre> genres, List<String> directors, List<String> cast,
            String coverProxyUrl, String backdropProxyUrl, List<TmdbItem> recommendations) {
    }

    public record TmdbDiscoverPage(
            String type,
            String feed,
            Integer genreId,
            Integer year,
            String sort,
            int page,
            int totalPages,
            int totalResults,
            List<TmdbItem> items) {
    }

    public record TmdbGenresResult(String type, List<TmdbCinemaClient.Genre> genres) {
    }

    private final TmdbCinemaClient client;
    private final CoverCacheService coverCache;
    private final CinemaUriValidator uriValidator;
    private final BoundedTtlCache<List<TmdbCinemaClient.Genre>> genresCache = new BoundedTtlCache<>(8);
    private final BoundedTtlCache<TmdbDiscoverPage> discoverCache = new BoundedTtlCache<>(256);
    private final BoundedTtlCache<TmdbDetail> detailCache = new BoundedTtlCache<>(256);

    public TmdbCinemaService(TmdbCinemaClient client,
                             CoverCacheService coverCache,
                             CinemaUriValidator uriValidator) {
        this.client = client;
        this.coverCache = coverCache;
        this.uriValidator = uriValidator;
    }

    public boolean isEnabled() {
        return client.isConfigured();
    }

    public TmdbGenresResult genresWithType(String rawType) {
        requireEnabled();
        String type = normalizeType(rawType);
        List<TmdbCinemaClient.Genre> cached = genresCache.get(type);
        if (cached != null) {
            return new TmdbGenresResult(type, cached);
        }
        List<TmdbCinemaClient.Genre> fetched = client.fetchGenres(type);
        if (!fetched.isEmpty()) {
            genresCache.put(type, fetched, GENRES_TTL_MS);
        }
        return new TmdbGenresResult(type, fetched);
    }

    public List<TmdbCinemaClient.Genre> genres(String rawType) {
        return genresWithType(rawType).genres();
    }

    public TmdbDiscoverPage discover(String rawType, String rawFeed, Integer genreId,
                                     Integer year, String rawSort, int rawPage) {
        requireEnabled();
        String type = normalizeType(rawType);
        String feed = normalizeFeed(rawFeed);
        String sort = normalizeSort(rawSort);
        int page = Math.max(1, Math.min(rawPage, 500));
        if (genreId != null && genreId <= 0) {
            throw new ApiException(400, "INVALID_GENRE", "genre 必须为正整数。");
        }
        if (year != null && (year < 1900 || year > 2100)) {
            throw new ApiException(400, "INVALID_YEAR", "year 必须在 1900..2100 之间。");
        }

        String key = type + "|" + feed + "|" + genreId + "|" + year + "|" + sort + "|" + page;
        TmdbDiscoverPage cached = discoverCache.get(key);
        if (cached != null) {
            return cached;
        }
        TmdbCinemaClient.RawTmdbPage raw = client.fetchPage(type, feed, genreId, year, sort, page);
        List<TmdbItem> items = raw.items().stream().map(TmdbCinemaService::toItem).toList();
        TmdbDiscoverPage result = new TmdbDiscoverPage(
                type, feed, genreId, year, sort,
                raw.page(), raw.totalPages(), raw.totalResults(), items);
        if (!items.isEmpty()) {
            discoverCache.put(key, result, CONTENT_TTL_MS);
        }
        return result;
    }

    public TmdbDetail detail(String rawType, long tmdbId) {
        if (rawType == null || rawType.isBlank()) {
            throw new ApiException(400, "INVALID_TYPE", "type 仅支持 movie 或 tv。");
        }
        String type = normalizeType(rawType);
        if (tmdbId <= 0) {
            throw new ApiException(400, "INVALID_TMDB_ID", "tmdbId 必须为正整数。");
        }
        requireEnabled();
        String key = type + "|" + tmdbId;
        TmdbDetail cached = detailCache.get(key);
        if (cached != null) return cached;

        var raw = client.fetchDetail(type, tmdbId);
        var result = new TmdbDetail(raw.id(), type, raw.title(), raw.originalTitle(), raw.tagline(), raw.overview(),
                raw.releaseDate(), extractYear(raw.releaseDate()), rate(raw.voteAverage()), raw.voteCount(),
                raw.runtimeMinutes(), raw.seasonCount(), raw.episodeCount(), raw.status(), raw.countries(),
                raw.genres(), raw.directors(), raw.cast(), toPosterProxyUrl(raw.posterPath()),
                toBackdropProxyUrl(raw.backdropPath()),
                raw.recommendations().stream().map(TmdbCinemaService::toItem).toList());
        detailCache.put(key, result, CONTENT_TTL_MS);
        return result;
    }

    private static TmdbItem toItem(TmdbCinemaClient.RawTmdbItem item) {
        return new TmdbItem(item.id(), item.title(), item.originalTitle(), item.overview(), item.releaseDate(),
                extractYear(item.releaseDate()), rate(item.voteAverage()), toPosterProxyUrl(item.posterPath()),
                toBackdropProxyUrl(item.backdropPath()), item.genreIds());
    }

    private static String rate(double average) {
        return average > 0 ? String.format(Locale.ROOT, "%.1f", average) : "";
    }

    private static String toBackdropProxyUrl(String path) {
        return toPosterProxyUrl(path, "&size=w1280");
    }

    public CoverCacheService.CoverData fetchPoster(String rawPath) {
        return fetchPoster(rawPath, null);
    }

    public CoverCacheService.CoverData fetchPoster(String rawPath, String rawSize) {
        String safeSize = normalizeImageSize(rawSize);
        String safePath = validatePosterPath(rawPath);
        URI uri = client.resolvePosterUri(safePath, safeSize);
        String cacheKey = sha256Hex(safeSize + ":" + safePath);
        return coverCache.getOrFetch("tmdb", cacheKey, () -> {
            if (!client.hasProxy() && !uriValidator.isSafe(uri)) {
                return null;
            }
            return client.downloadPoster(uri);
        });
    }

    private static String normalizeImageSize(String rawSize) {
        String size = rawSize == null || rawSize.isBlank() ? "w500" : rawSize.trim().toLowerCase(Locale.ROOT);
        return TmdbCinemaClient.requireImageSize(size);
    }

    String validatePosterPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new ApiException(400, "INVALID_POSTER_PATH", "TMDB 海报路径不能为空。");
        }
        String trimmed = rawPath.trim();
        if (trimmed.contains("..") || !POSTER_PATH_PATTERN.matcher(trimmed).matches()) {
            throw new ApiException(400, "INVALID_POSTER_PATH", "仅允许标准单段 TMDB 海报路径。");
        }
        return trimmed;
    }

    static String toPosterProxyUrl(String posterPath) {
        return toPosterProxyUrl(posterPath, "");
    }

    private static String toPosterProxyUrl(String posterPath, String sizeQuery) {
        if (posterPath == null || posterPath.isBlank()) {
            return "";
        }
        String trimmed = posterPath.trim();
        if (trimmed.contains("..") || !POSTER_PATH_PATTERN.matcher(trimmed).matches()) {
            return "";
        }
        return "/api/v1/cinema/tmdb-poster?path=" + URLEncoder.encode(trimmed, StandardCharsets.UTF_8) + sizeQuery;
    }

    private void requireEnabled() {
        if (!isEnabled()) {
            throw new ApiException(503, "TMDB_NOT_CONFIGURED",
                    "未配置 MANGASHELF_TMDB_API_KEY，TMDB 片库通道未启用。");
        }
    }

    private static String normalizeType(String raw) {
        String val = (raw == null || raw.isBlank()) ? "movie" : raw.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_TYPES.contains(val)) {
            throw new ApiException(400, "INVALID_TYPE", "type 仅支持 movie 或 tv。");
        }
        return val;
    }

    private static String normalizeFeed(String raw) {
        String val = (raw == null || raw.isBlank()) ? "trending" : raw.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_FEEDS.contains(val)) {
            throw new ApiException(400, "INVALID_FEED",
                    "feed 仅支持 trending、now_playing、on_the_air、top_rated 或 discover。");
        }
        return val;
    }

    private static String normalizeSort(String raw) {
        String val = (raw == null || raw.isBlank()) ? "popularity" : raw.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_SORTS.contains(val)) {
            throw new ApiException(400, "INVALID_SORT", "sort 仅支持 popularity、rating 或 date。");
        }
        return val;
    }

    private static String extractYear(String date) {
        return (date != null && date.length() >= 4) ? date.substring(0, 4) : "";
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
