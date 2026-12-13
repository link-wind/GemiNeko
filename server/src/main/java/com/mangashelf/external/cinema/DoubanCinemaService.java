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
 * 豆瓣电影/剧集发现与严格白名单海报代理服务：
 * - 先通过严格正则锁定 https://img[1-9].doubanio.com/view/photo/... 白名单，命中磁盘缓存零 DNS；
 * - 回源阶段在直连模式执行公网防 SSRF 校验，显式配置代理时交由出口代理解析以避免 fake-ip/本地 DNS 误杀。
 */
@Service
public class DoubanCinemaService {

    private static final long TAGS_TTL_MS = Duration.ofHours(12).toMillis();
    private static final long DISCOVER_TTL_MS = Duration.ofHours(2).toMillis();
    private static final long STALE_TTL_MS = Duration.ofHours(24).toMillis();
    private static final int SHARED_PAGE1_FETCH_LIMIT = 28;
    private static final Set<String> ALLOWED_TYPES = Set.of("movie", "tv");
    private static final Set<String> ALLOWED_SORTS = Set.of("recommend", "time", "rank");
    private static final Pattern DOUBAN_POSTER_PATTERN = Pattern.compile(
            "^https://img[1-9]\\.doubanio\\.com/view/photo/[A-Za-z0-9_/-]+\\.(jpg|jpeg|png|webp)$");

    public record DoubanItem(
            String doubanId,
            String title,
            String rate,
            String coverProxyUrl,
            String doubanUrl,
            String episodesInfo,
            boolean isNew) {
    }

    public record DoubanDiscoverPage(
            String type,
            String tag,
            String sort,
            int page,
            int limit,
            boolean hasMore,
            List<DoubanItem> items) {
    }

    public record DoubanTagsResult(String type, List<String> tags) {
    }

    private final DoubanCinemaClient client;
    private final CoverCacheService coverCache;
    private final CinemaUriValidator uriValidator;
    private final BoundedTtlCache<List<String>> tagsCache = new BoundedTtlCache<>(16);
    private final BoundedTtlCache<List<String>> staleTagsCache = new BoundedTtlCache<>(16);
    private final BoundedTtlCache<DoubanDiscoverPage> discoverCache = new BoundedTtlCache<>(256);
    private final BoundedTtlCache<DoubanDiscoverPage> staleDiscoverCache = new BoundedTtlCache<>(256);

    public DoubanCinemaService(DoubanCinemaClient client,
                               CoverCacheService coverCache,
                               CinemaUriValidator uriValidator) {
        this.client = client;
        this.coverCache = coverCache;
        this.uriValidator = uriValidator;
    }

    public DoubanTagsResult tagsWithType(String rawType) {
        String type = normalizeType(rawType);
        List<String> cached = tagsCache.get(type);
        if (cached != null) {
            return new DoubanTagsResult(type, cached);
        }
        try {
            List<String> fetched = client.fetchTags(type);
            if (!fetched.isEmpty()) {
                tagsCache.put(type, fetched, TAGS_TTL_MS);
                staleTagsCache.put(type, fetched, STALE_TTL_MS);
            }
            return new DoubanTagsResult(type, fetched);
        } catch (ApiException e) {
            List<String> stale = staleTagsCache.get(type);
            if (stale != null && !stale.isEmpty()) {
                return new DoubanTagsResult(type, stale);
            }
            throw e;
        }
    }

    public List<String> tags(String rawType) {
        return tagsWithType(rawType).tags();
    }

    public DoubanDiscoverPage discover(String rawType, String rawTag, String rawSort, int rawPage, int rawLimit) {
        String type = normalizeType(rawType);
        String tag = normalizeTag(rawTag);
        String sort = normalizeSort(rawSort);
        int page = Math.max(1, Math.min(rawPage, 10));
        int limit = Math.max(1, Math.min(rawLimit, 40));

        // 首页(14/20)、播放页(12)与索引页(28)在第 1 页共享同一份 28 条上游抓取缓存，显著降低豆瓣请求频次
        int fetchLimit = (page == 1 && limit <= SHARED_PAGE1_FETCH_LIMIT) ? SHARED_PAGE1_FETCH_LIMIT : limit;
        String key = type + "|" + tag + "|" + sort + "|" + page + "|" + fetchLimit;
        DoubanDiscoverPage cached = discoverCache.get(key);
        if (cached != null) {
            return slicePage(cached, limit);
        }
        int pageStart = (page - 1) * fetchLimit;
        try {
            List<DoubanCinemaClient.RawSubject> rawItems = client.fetchSubjects(type, tag, sort, pageStart, fetchLimit);
            List<DoubanItem> items = rawItems.stream()
                    .map(r -> new DoubanItem(
                            r.id(),
                            r.title(),
                            r.rate(),
                            toPosterProxyUrl(r.cover()),
                            r.url(),
                            r.episodesInfo(),
                            r.isNew()))
                    .toList();
            boolean hasMore = items.size() >= fetchLimit && page < 10;
            DoubanDiscoverPage fetched = new DoubanDiscoverPage(type, tag, sort, page, fetchLimit, hasMore, items);
            if (!items.isEmpty()) {
                discoverCache.put(key, fetched, DISCOVER_TTL_MS);
                staleDiscoverCache.put(key, fetched, STALE_TTL_MS);
            }
            return slicePage(fetched, limit);
        } catch (ApiException e) {
            DoubanDiscoverPage stale = staleDiscoverCache.get(key);
            if (stale != null && !stale.items().isEmpty()) {
                return slicePage(stale, limit);
            }
            throw e;
        }
    }

    private static DoubanDiscoverPage slicePage(DoubanDiscoverPage full, int limit) {
        if (full.limit() == limit && full.items().size() <= limit) {
            return full;
        }
        List<DoubanItem> sliced = full.items().size() > limit ? full.items().subList(0, limit) : full.items();
        boolean hasMore = (full.items().size() > limit || full.hasMore()) && full.page() < 10;
        return new DoubanDiscoverPage(full.type(), full.tag(), full.sort(), full.page(), limit, hasMore, List.copyOf(sliced));
    }

    public CoverCacheService.CoverData fetchPoster(String rawUrl) {
        URI uri = parseWhitelistedDoubanPoster(rawUrl);
        String cacheKey = sha256Hex(uri.toString());
        return coverCache.getOrFetch("douban", cacheKey, () -> {
            if (!client.hasProxy() && !uriValidator.isSafe(uri)) {
                return null;
            }
            return client.downloadPoster(uri);
        });
    }

    URI parseWhitelistedDoubanPoster(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new ApiException(400, "INVALID_POSTER_URL", "豆瓣海报地址不能为空。");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.contains("..") || !DOUBAN_POSTER_PATTERN.matcher(trimmed).matches()) {
            throw new ApiException(400, "INVALID_POSTER_URL", "仅允许标准豆瓣 HTTPS 海报地址。");
        }
        try {
            return URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "INVALID_POSTER_URL", "海报地址格式无效。");
        }
    }

    static String toPosterProxyUrl(String rawCover) {
        if (rawCover == null || rawCover.isBlank()) {
            return "";
        }
        String trimmed = rawCover.trim();
        if (trimmed.contains("..") || !DOUBAN_POSTER_PATTERN.matcher(trimmed).matches()) {
            return "";
        }
        return "/api/v1/cinema/douban-poster?url=" + URLEncoder.encode(trimmed, StandardCharsets.UTF_8);
    }

    private static String normalizeType(String raw) {
        String val = (raw == null || raw.isBlank()) ? "movie" : raw.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_TYPES.contains(val)) {
            throw new ApiException(400, "INVALID_TYPE", "type 仅支持 movie 或 tv。");
        }
        return val;
    }

    private static String normalizeTag(String raw) {
        String val = (raw == null || raw.isBlank()) ? "热门" : raw.trim();
        if (val.length() > 32) {
            throw new ApiException(400, "INVALID_TAG", "tag 长度不能超过 32 字符。");
        }
        return val;
    }

    private static String normalizeSort(String raw) {
        String val = (raw == null || raw.isBlank()) ? "recommend" : raw.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_SORTS.contains(val)) {
            throw new ApiException(400, "INVALID_SORT", "sort 仅支持 recommend、time 或 rank。");
        }
        return val;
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
