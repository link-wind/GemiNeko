package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;
import com.mangashelf.config.MangaShelfProperties;
import com.mangashelf.config.ProviderUnavailableException;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * 影视专区公开聚合服务：
 * - 通过 {@link ExecutorService#submit(java.util.concurrent.Callable)} 获取可真正中断虚拟线程的 {@link Future}；
 * - 缓存写入全部校验 {@link CinemaCache#currentGeneration()}，彻底防止变更后陈旧在途任务回填；
 * - 搜索仅在全部参与片源成功时写入 5 分钟缓存，避免局部超时/故障污染缓存。
 */
@Service
public class CinemaAggregationService {

    private static final int MAX_QUERY_LEN = 100;
    private static final int MAX_VOD_ID_LEN = 64;
    private static final Pattern NON_WORD = Pattern.compile("[\\s\\p{Punct}·・：:，,。！？!？（）()【】\\[\\]《》<>]+");

    public record Capabilities(
            boolean doubanEnabled,
            boolean tmdbEnabled,
            int enabledSourceCount,
            String defaultChannel) {
    }

    public record SourceStatus(
            String sourceKey,
            String sourceName,
            String status,
            int latencyMs,
            int hitCount,
            String error) {
    }

    public record SearchHit(
            String sourceKey,
            String sourceName,
            String vodId,
            String title,
            String cover,
            String remarks,
            String year,
            String area,
            String typeName,
            String updatedAt,
            int episodeCount,
            boolean hasM3u8,
            int latencyMs,
            int matchScore) {
    }

    public record SearchResponse(
            String query,
            int totalHits,
            List<SearchHit> items,
            List<SourceStatus> sourceStatuses) {
    }

    private record SingleSourceSearch(
            CinemaSource source,
            SourceStatus status,
            List<MacCmsClient.VodSummary> items) {
    }

    private final CinemaSourceRepository repository;
    private final MacCmsClient macCmsClient;
    private final TmdbCinemaService tmdbService;
    private final CinemaCache cache;
    private final int sourceTimeoutMs;
    private final int searchTimeoutMs;
    private final int maxConcurrency;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public CinemaAggregationService(CinemaSourceRepository repository,
                                    MacCmsClient macCmsClient,
                                    TmdbCinemaService tmdbService,
                                    CinemaCache cache,
                                    MangaShelfProperties props) {
        this.repository = repository;
        this.macCmsClient = macCmsClient;
        this.tmdbService = tmdbService;
        this.cache = cache;
        MangaShelfProperties.Cinema cfg = props.effectiveCinema();
        this.sourceTimeoutMs = cfg.effectiveSourceTimeoutMs();
        this.searchTimeoutMs = cfg.effectiveSearchTimeoutMs();
        this.maxConcurrency = cfg.effectiveMaxConcurrency();
    }

    public Capabilities capabilities() {
        int enabledCount = repository.countEnabled(false);
        boolean tmdbEnabled = tmdbService.isEnabled();
        String defaultChannel = enabledCount > 0 ? "latest" : (tmdbEnabled ? "tmdb" : "douban");
        return new Capabilities(true, tmdbEnabled, enabledCount, defaultChannel);
    }

    public List<CinemaSource.CinemaSourcePublic> publicSources(boolean includeAdult) {
        return repository.findEnabled(includeAdult).stream()
                .map(CinemaSource::toPublicSummary)
                .toList();
    }

    public List<MacCmsClient.Category> categories(String sourceKey, boolean includeAdult) {
        long startGen = cache.currentGeneration();
        CinemaSource source = requireAccessibleSource(sourceKey, includeAdult);
        String cacheKey = source.sourceKey();
        List<MacCmsClient.Category> cached = cache.categories.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        try {
            List<MacCmsClient.Category> fetched = macCmsClient.fetchCategories(source);
            if (!fetched.isEmpty()) {
                cache.putIfCurrent(cache.categories, cacheKey, fetched, CinemaCache.CATEGORIES_TTL_MS, startGen);
            }
            return fetched;
        } catch (ProviderUnavailableException e) {
            throw new ApiException(503, "SOURCE_UNAVAILABLE", "片源暂时熔断或繁忙，请稍后重试。");
        } catch (Exception e) {
            throw new ApiException(503, "SOURCE_FETCH_FAILED",
                    "读取片源分类失败：" + MacCmsClient.safeErrorSummary(e));
        }
    }

    public MacCmsClient.PageResult latest(String sourceKey, Integer typeId, int page, boolean includeAdult) {
        long startGen = cache.currentGeneration();
        CinemaSource source = requireAccessibleSource(sourceKey, includeAdult);
        int safePage = Math.max(1, Math.min(page, 200));
        if (typeId != null && typeId <= 0) {
            throw new ApiException(400, "INVALID_TYPE_ID", "typeId 必须为正整数。");
        }
        String cacheKey = source.sourceKey() + "|" + (typeId == null ? "all" : typeId) + "|" + safePage;
        MacCmsClient.PageResult cached = cache.latest.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        try {
            MacCmsClient.PageResult fetched = macCmsClient.fetchLatest(source, typeId, safePage);
            if (!fetched.items().isEmpty()) {
                cache.putIfCurrent(cache.latest, cacheKey, fetched, CinemaCache.LATEST_TTL_MS, startGen);
            }
            return fetched;
        } catch (ProviderUnavailableException e) {
            throw new ApiException(503, "SOURCE_UNAVAILABLE", "片源暂时熔断或繁忙，请稍后重试。");
        } catch (Exception e) {
            throw new ApiException(503, "SOURCE_FETCH_FAILED",
                    "读取片源最新列表失败：" + MacCmsClient.safeErrorSummary(e));
        }
    }

    public SearchResponse search(String rawQuery, String sourcesCsv, boolean includeAdult) {
        if (rawQuery == null || rawQuery.isBlank()) {
            throw new ApiException(400, "EMPTY_QUERY", "搜索关键词不能为空。");
        }
        String query = rawQuery.trim();
        if (query.length() > MAX_QUERY_LEN) {
            throw new ApiException(400, "QUERY_TOO_LONG", "搜索关键词不能超过 100 字符。");
        }

        long startGen = cache.currentGeneration();
        List<CinemaSource> candidates = repository.findEnabled(includeAdult);
        Set<String> filterKeys = parseSourceFilter(sourcesCsv);
        List<CinemaSource> targets = filterKeys.isEmpty()
                ? candidates
                : candidates.stream().filter(s -> filterKeys.contains(s.sourceKey())).toList();

        if (targets.isEmpty()) {
            return new SearchResponse(query, 0, List.of(), List.of());
        }

        String cacheKey = query.toLowerCase(Locale.ROOT)
                + "|" + includeAdult
                + "|" + String.join(",", targets.stream().map(CinemaSource::sourceKey).toList());
        SearchResponse cached = cache.search.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(searchTimeoutMs);
        Semaphore permits = new Semaphore(Math.max(1, maxConcurrency));
        Duration perSourceTimeout = Duration.ofMillis(Math.min(sourceTimeoutMs, searchTimeoutMs));

        List<Future<SingleSourceSearch>> futures = new ArrayList<>(targets.size());
        for (CinemaSource source : targets) {
            futures.add(executor.submit(
                    () -> searchSingleSource(source, query, perSourceTimeout, deadlineNanos, permits)));
        }

        List<SourceStatus> statuses = new ArrayList<>(targets.size());
        record RankedHit(SearchHit hit, int sourcePriority) {
        }
        List<RankedHit> rankedHits = new ArrayList<>();
        String normalizedQuery = normalizeForMatch(query);
        int okSources = 0;

        for (int i = 0; i < targets.size(); i++) {
            CinemaSource source = targets.get(i);
            Future<SingleSourceSearch> future = futures.get(i);
            long remainingMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            SingleSourceSearch single;
            try {
                single = future.get(remainingMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                single = new SingleSourceSearch(
                        source,
                        new SourceStatus(source.sourceKey(), source.name(), "TIMEOUT", searchTimeoutMs, 0, "超出总搜索预算"),
                        List.of());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                future.cancel(true);
                single = new SingleSourceSearch(
                        source,
                        new SourceStatus(source.sourceKey(), source.name(), "FAILED", 0, 0, "搜索被中断"),
                        List.of());
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                single = new SingleSourceSearch(
                        source,
                        new SourceStatus(source.sourceKey(), source.name(), "FAILED", 0, 0,
                                MacCmsClient.safeErrorSummary(cause)),
                        List.of());
            }

            statuses.add(single.status());
            if ("OK".equals(single.status().status())) {
                okSources++;
            }
            for (MacCmsClient.VodSummary item : single.items()) {
                int score = computeMatchScore(normalizedQuery, item.title());
                rankedHits.add(new RankedHit(
                        new SearchHit(
                                item.sourceKey(),
                                item.sourceName(),
                                item.vodId(),
                                item.title(),
                                item.cover(),
                                item.remarks(),
                                item.year(),
                                item.area(),
                                item.typeName(),
                                item.updatedAt(),
                                item.episodeCount(),
                                item.hasM3u8(),
                                single.status().latencyMs(),
                                score),
                        source.priority()));
            }
        }

        rankedHits.sort(Comparator
                .comparingInt((RankedHit r) -> r.hit().matchScore()).reversed()
                .thenComparing(Comparator.comparing((RankedHit r) -> r.hit().hasM3u8()).reversed())
                .thenComparingInt(RankedHit::sourcePriority)
                .thenComparingInt(r -> r.hit().latencyMs()));

        List<SearchHit> sortedItems = rankedHits.stream().map(RankedHit::hit).toList();
        SearchResponse response = new SearchResponse(query, sortedItems.size(), sortedItems, List.copyOf(statuses));
        // 仅在全部目标源正常响应时缓存，防止局部超时/熔断的退化结果污染 5 分钟缓存
        if (okSources == targets.size()) {
            cache.putIfCurrent(cache.search, cacheKey, response, CinemaCache.SEARCH_TTL_MS, startGen);
        }
        return response;
    }

    public MacCmsClient.VodDetail detail(String sourceKey, String vodId, boolean includeAdult) {
        if (vodId == null || vodId.isBlank() || vodId.trim().length() > MAX_VOD_ID_LEN) {
            throw new ApiException(400, "INVALID_VOD_ID", "vodId 无效。");
        }
        long startGen = cache.currentGeneration();
        CinemaSource source = requireAccessibleSource(sourceKey, includeAdult);
        String trimmedId = vodId.trim();
        String cacheKey = source.sourceKey() + "|" + trimmedId;
        MacCmsClient.VodDetail cached = cache.detail.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        try {
            MacCmsClient.VodDetail fetched = macCmsClient.fetchDetail(source, trimmedId);
            if (fetched == null) {
                throw new ApiException(404, "CINEMA_ITEM_NOT_FOUND", "未在该片源中找到对应影视条目。");
            }
            cache.putIfCurrent(cache.detail, cacheKey, fetched, CinemaCache.DETAIL_TTL_MS, startGen);
            return fetched;
        } catch (ProviderUnavailableException e) {
            throw new ApiException(503, "SOURCE_UNAVAILABLE", "该片源暂时熔断或繁忙，请切换其他片源。");
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(503, "SOURCE_FETCH_FAILED",
                    "读取片源详情失败：" + MacCmsClient.safeErrorSummary(e));
        }
    }

    private SingleSourceSearch searchSingleSource(CinemaSource source,
                                                  String query,
                                                  Duration perSourceTimeout,
                                                  long deadlineNanos,
                                                  Semaphore permits) {
        long startNanos = System.nanoTime();
        long waitMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - startNanos));
        if (waitMs == 0L) {
            return new SingleSourceSearch(
                    source,
                    new SourceStatus(source.sourceKey(), source.name(), "TIMEOUT", 0, 0, "超出总搜索预算"),
                    List.of());
        }
        boolean acquired = false;
        try {
            acquired = permits.tryAcquire(waitMs, TimeUnit.MILLISECONDS);
            if (!acquired) {
                return new SingleSourceSearch(
                        source,
                        new SourceStatus(source.sourceKey(), source.name(), "TIMEOUT", elapsedMs(startNanos), 0, "并发排队超时"),
                        List.of());
            }
            long remainMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainMs <= 50L) {
                return new SingleSourceSearch(
                        source,
                        new SourceStatus(source.sourceKey(), source.name(), "TIMEOUT", elapsedMs(startNanos), 0, "超出总搜索预算"),
                        List.of());
            }
            Duration effectiveTimeout = Duration.ofMillis(Math.min(perSourceTimeout.toMillis(), remainMs));
            List<MacCmsClient.VodSummary> items = macCmsClient.search(source, query, effectiveTimeout);
            return new SingleSourceSearch(
                    source,
                    new SourceStatus(source.sourceKey(), source.name(), "OK", elapsedMs(startNanos), items.size(), ""),
                    items);
        } catch (ProviderUnavailableException e) {
            String status = "BULKHEAD_REJECTED".equalsIgnoreCase(e.getReason()) ? "BUSY" : "CIRCUIT_OPEN";
            return new SingleSourceSearch(
                    source,
                    new SourceStatus(source.sourceKey(), source.name(), status, elapsedMs(startNanos), 0,
                            MacCmsClient.safeErrorSummary(e)),
                    List.of());
        } catch (HttpTimeoutException e) {
            return new SingleSourceSearch(
                    source,
                    new SourceStatus(source.sourceKey(), source.name(), "TIMEOUT", elapsedMs(startNanos), 0, "上游响应超时"),
                    List.of());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new SingleSourceSearch(
                    source,
                    new SourceStatus(source.sourceKey(), source.name(), "TIMEOUT", elapsedMs(startNanos), 0, "请求超时取消"),
                    List.of());
        } catch (Exception e) {
            return new SingleSourceSearch(
                    source,
                    new SourceStatus(source.sourceKey(), source.name(), "FAILED", elapsedMs(startNanos), 0,
                            MacCmsClient.safeErrorSummary(e)),
                    List.of());
        } finally {
            if (acquired) {
                permits.release();
            }
        }
    }

    private CinemaSource requireAccessibleSource(String sourceKey, boolean includeAdult) {
        if (sourceKey == null || sourceKey.isBlank()) {
            throw new ApiException(404, "SOURCE_NOT_FOUND", "片源不存在或未启用。");
        }
        CinemaSource source = repository.findBySourceKey(sourceKey.trim().toLowerCase(Locale.ROOT))
                .orElseThrow(() -> new ApiException(404, "SOURCE_NOT_FOUND", "片源不存在或未启用。"));
        if (!source.enabled() || (source.isAdult() && !includeAdult)) {
            throw new ApiException(404, "SOURCE_NOT_FOUND", "片源不存在或未启用。");
        }
        return source;
    }

    private static Set<String> parseSourceFilter(String csv) {
        Set<String> out = new LinkedHashSet<>();
        if (csv == null || csv.isBlank()) {
            return out;
        }
        for (String part : csv.split(",")) {
            String key = part.trim().toLowerCase(Locale.ROOT);
            if (!key.isEmpty()) {
                out.add(key);
            }
        }
        return out;
    }

    static int computeMatchScore(String normalizedQuery, String rawTitle) {
        String normTitle = normalizeForMatch(rawTitle);
        if (normalizedQuery.isEmpty() || normTitle.isEmpty()) {
            return 0;
        }
        if (normTitle.equals(normalizedQuery)) {
            return 3;
        }
        if (normTitle.startsWith(normalizedQuery) || normTitle.contains(normalizedQuery)) {
            return 2;
        }
        if (normalizedQuery.contains(normTitle)) {
            return 1;
        }
        return 0;
    }

    private static String normalizeForMatch(String text) {
        if (text == null) {
            return "";
        }
        return NON_WORD.matcher(text.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    private static int elapsedMs(long startNanos) {
        return (int) Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
