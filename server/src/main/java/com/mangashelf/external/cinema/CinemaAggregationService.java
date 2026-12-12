package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;
import com.mangashelf.config.MangaShelfProperties;
import com.mangashelf.config.ProviderResilienceGuard;
import com.mangashelf.config.ProviderUnavailableException;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 影视专区公开聚合服务：
 * - 通过 {@link ExecutorCompletionService} 按完成顺序消费结果，使用 {@link Future#cancel} 中断在途请求；
 * - 缓存写入全部校验 {@link CinemaCache#currentGeneration()}，彻底防止变更后陈旧在途任务回填；
 * - 单源成功即缓存，整次响应仅在全部参与片源成功时缓存。
 */
@Service
public class CinemaAggregationService {

    private static final int MAX_QUERY_LEN = 100;
    private static final int MAX_VOD_ID_LEN = 64;
    private static final long MIN_DISPATCH_BUDGET_MS = 100L;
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

    private record SourceResult(SourceStatus status, List<SearchHit> items, int sourcePriority) {
    }

    private static final Comparator<CinemaSource> SEARCH_ORDER = Comparator
            .comparing((CinemaSource s) -> "FAILED".equals(s.lastStatus()))
            .thenComparingInt(CinemaSource::priority)
            .thenComparing(CinemaSource::lastLatencyMs, Comparator.nullsLast(Comparator.naturalOrder()));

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

    private static String validateQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            throw new ApiException(400, "EMPTY_QUERY", "搜索关键词不能为空。");
        }
        String query = rawQuery.trim();
        if (query.length() > MAX_QUERY_LEN) {
            throw new ApiException(400, "QUERY_TOO_LONG", "搜索关键词不能超过 100 字符。");
        }
        return query;
    }

    public SearchResponse search(String rawQuery, String sourcesCsv, boolean includeAdult) {
        SearchBatch batch = new SearchBatch(rawQuery, sourcesCsv, includeAdult);
        String cacheKey = batch.query.toLowerCase(Locale.ROOT) + "|" + includeAdult
                + "|" + String.join(",", batch.targets.stream().map(CinemaSource::sourceKey).toList());
        SearchResponse cached = cache.search.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        // 常规接口仍按原片源顺序返回状态，调度与完成顺序不影响同分条目的稳定排序。
        Map<String, SourceResult> results = new HashMap<>();
        batch.collect(result -> results.put(result.status().sourceKey(), result));
        List<SourceStatus> statuses = new ArrayList<>();
        List<SearchHit> hits = new ArrayList<>();
        for (CinemaSource source : batch.targets) {
            SourceResult result = results.get(source.sourceKey());
            statuses.add(result.status());
            hits.addAll(result.items());
        }
        hits.sort(Comparator.comparingInt(SearchHit::matchScore).reversed()
                .thenComparing(SearchHit::hasM3u8, Comparator.reverseOrder())
                .thenComparingInt(hit -> results.get(hit.sourceKey()).sourcePriority())
                .thenComparingInt(SearchHit::latencyMs));
        SearchResponse response = new SearchResponse(batch.query, hits.size(), List.copyOf(hits), List.copyOf(statuses));
        if (!statuses.isEmpty() && statuses.stream().allMatch(status -> "OK".equals(status.status()))) {
            cache.putIfCurrent(cache.search, cacheKey, response, CinemaCache.SEARCH_TTL_MS, batch.startGen);
        }
        return response;
    }

    public SseEmitter searchStream(String rawQuery, String sourcesCsv, boolean includeAdult) {
        SearchBatch batch = new SearchBatch(rawQuery, sourcesCsv, includeAdult);
        SseEmitter emitter = new SseEmitter(searchTimeoutMs + 2000L);
        Object sendLock = new Object();
        class Stream {
            int completed;
            int hits;

            void send(String name, Object data) {
                synchronized (sendLock) {
                    if (batch.closed.get()) return;
                    try {
                        emitter.send(SseEmitter.event().name(name).data(data));
                    } catch (IOException | IllegalStateException e) {
                        // 客户端断开写失败时立即释放上游任务并结束异步上下文，避免挂满超时窗口。
                        batch.cancel();
                        try {
                            emitter.completeWithError(e);
                        } catch (Exception ignored) {
                            // 响应已被容器关闭时忽略二次完成异常
                        }
                    }
                }
            }

            void run() {
                int total = batch.targets.size();
                try {
                    send("start", Map.of("query", batch.query, "totalSources", total));
                    batch.collect(result -> {
                        send("source", result);
                        completed++;
                        hits += result.items().size();
                    });
                    synchronized (sendLock) {
                        send("done", Map.of("query", batch.query, "totalSources", total,
                                "completedSources", completed, "totalHits", hits));
                        if (batch.closed.compareAndSet(false, true)) emitter.complete();
                    }
                } catch (RuntimeException e) {
                    synchronized (sendLock) {
                        if (batch.closed.compareAndSet(false, true)) emitter.completeWithError(e);
                    }
                } finally {
                    batch.cancel();
                }
            }
        }
        FutureTask<Void> coordinator = new FutureTask<>(new Stream()::run, null);
        Runnable disconnect = () -> {
            batch.cancel();
            coordinator.cancel(true);
        };
        emitter.onCompletion(disconnect);
        emitter.onTimeout(disconnect);
        emitter.onError(error -> disconnect.run());
        executor.execute(coordinator);
        return emitter;
    }

    /** 每次搜索只有一个协调线程，按完成顺序取结果。回调线程可直接取消正在回源的任务。 */
    private final class SearchBatch {
        final long startGen = cache.currentGeneration();
        final String query;
        final String normalizedQuery;
        final List<CinemaSource> targets;
        final AtomicBoolean closed = new AtomicBoolean();
        final Map<Future<SourceResult>, CinemaSource> pending = new ConcurrentHashMap<>();
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(searchTimeoutMs);

        SearchBatch(String rawQuery, String sourcesCsv, boolean includeAdult) {
            query = validateQuery(rawQuery);
            normalizedQuery = normalizeForMatch(query);
            Set<String> keys = parseSourceFilter(sourcesCsv);
            targets = repository.findEnabled(includeAdult).stream()
                    .filter(s -> keys.isEmpty() || keys.contains(s.sourceKey())).toList();
        }

        void cancel() {
            closed.set(true);
            pending.keySet().forEach(future -> future.cancel(true));
        }

        void collect(Consumer<SourceResult> accept) {
            List<CinemaSource> misses = new ArrayList<>();
            for (CinemaSource source : targets.stream().sorted(SEARCH_ORDER).toList()) {
                if (closed.get()) return;
                var cached = cache.sourceSearch.get(key(source));
                if (cached != null) accept.accept(success(source, cached));
                else misses.add(source);
            }

            // 只提交空闲名额对应的任务，避免先提交的快源与排队慢源争抢信号量。
            var completions = new ExecutorCompletionService<SourceResult>(executor);
            int next = 0;
            try {
                while (!closed.get() && (next < misses.size() || !pending.isEmpty())) {
                    while (next < misses.size() && pending.size() < maxConcurrency
                            && !closed.get()
                            && TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()) >= MIN_DISPATCH_BUDGET_MS) {
                        CinemaSource source = misses.get(next++);
                        Future<SourceResult> task = completions.submit(() -> fetch(source));
                        pending.put(task, source);
                        if (closed.get()) task.cancel(true);
                    }
                    if (closed.get()) return;
                    Future<SourceResult> ready = completions.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                    if (ready == null) break;
                    CinemaSource source = pending.remove(ready);
                    if (closed.get()) return;
                    try {
                        accept.accept(ready.get());
                    } catch (CancellationException e) {
                        if (closed.get()) return;
                        accept.accept(failure(source, "TIMEOUT", searchTimeoutMs, "请求超时取消"));
                    } catch (ExecutionException e) {
                        accept.accept(failure(source, "FAILED", 0, MacCmsClient.safeErrorSummary(e.getCause())));
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                pending.keySet().forEach(task -> task.cancel(true));
            }
            // 先统一中断，再逐一发送超时状态，避免慢客户端阻塞取消。
            if (closed.get()) return;
            for (CinemaSource source : pending.values()) {
                accept.accept(failure(source, "TIMEOUT", searchTimeoutMs, "超出总搜索预算"));
            }
            for (; next < misses.size(); next++) {
                accept.accept(failure(misses.get(next), "TIMEOUT", searchTimeoutMs, "超出总搜索预算"));
            }
        }

        private String key(CinemaSource source) {
            return source.sourceKey() + "|" + query.toLowerCase(Locale.ROOT);
        }

        private SourceResult fetch(CinemaSource source) {
            long start = System.nanoTime();
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - start);
            if (remaining < MIN_DISPATCH_BUDGET_MS || closed.get()) {
                return failure(source, "TIMEOUT", 0, "超出总搜索预算");
            }
            try {
                Duration timeout = Duration.ofMillis(Math.min(sourceTimeoutMs, remaining));
                var items = macCmsClient.search(source, query, timeout);
                if (closed.get() || System.nanoTime() >= deadline) {
                    return failure(source, "TIMEOUT", elapsedMs(start), "请求超时取消");
                }
                var entry = new CinemaCache.SingleSourceCacheEntry(items, elapsedMs(start));
                cache.putIfCurrent(cache.sourceSearch, key(source), entry, CinemaCache.SOURCE_SEARCH_TTL_MS, startGen);
                return success(source, entry);
            } catch (ProviderResilienceGuard.CallerBudgetExceededException e) {
                return failure(source, "TIMEOUT", elapsedMs(start), "超出总搜索预算");
            } catch (ProviderUnavailableException e) {
                String status = "BULKHEAD_REJECTED".equalsIgnoreCase(e.getReason()) ? "BUSY" : "CIRCUIT_OPEN";
                return failure(source, status, elapsedMs(start), MacCmsClient.safeErrorSummary(e));
            } catch (HttpTimeoutException e) {
                return failure(source, "TIMEOUT", elapsedMs(start), "上游响应超时");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return failure(source, "TIMEOUT", elapsedMs(start), "请求超时取消");
            } catch (Exception e) {
                return failure(source, "FAILED", elapsedMs(start), MacCmsClient.safeErrorSummary(e));
            }
        }

        private SourceResult success(CinemaSource source, CinemaCache.SingleSourceCacheEntry entry) {
            List<SearchHit> hits = entry.items().stream().map(item -> new SearchHit(
                    item.sourceKey(), item.sourceName(), item.vodId(), item.title(), item.cover(),
                    item.remarks(), item.year(), item.area(), item.typeName(), item.updatedAt(),
                    item.episodeCount(), item.hasM3u8(), entry.latencyMs(), computeMatchScore(normalizedQuery, item.title())))
                    .toList();
            return new SourceResult(new SourceStatus(source.sourceKey(), source.name(), "OK",
                    entry.latencyMs(), hits.size(), ""), hits, source.priority());
        }

        private SourceResult failure(CinemaSource source, String status, int latency, String message) {
            return new SourceResult(new SourceStatus(source.sourceKey(), source.name(), status, latency, 0, message),
                    List.of(), source.priority());
        }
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
