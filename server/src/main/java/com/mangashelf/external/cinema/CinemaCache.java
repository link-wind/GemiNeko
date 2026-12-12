package com.mangashelf.external.cinema;

import com.mangashelf.external.provider.BoundedTtlCache;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * 影视专区短期有界内存缓存：
 * - 带单调递增 {@code generation} 代际号；
 * - 管理员变更片源提交事务后调用 {@link #invalidateAllMacCms()}，彻底杜绝提交前或慢在途请求回填陈旧结果。
 */
@Component
class CinemaCache {

    static final long CATEGORIES_TTL_MS = Duration.ofHours(6).toMillis();
    static final long LATEST_TTL_MS = Duration.ofMinutes(5).toMillis();
    static final long SEARCH_TTL_MS = Duration.ofMinutes(5).toMillis();
    static final long SOURCE_SEARCH_TTL_MS = Duration.ofMinutes(5).toMillis();
    static final long DETAIL_TTL_MS = Duration.ofMinutes(10).toMillis();

    record SingleSourceCacheEntry(List<MacCmsClient.VodSummary> items, int latencyMs) {
        SingleSourceCacheEntry {
            items = List.copyOf(items);
        }
    }

    private long generation;

    final BoundedTtlCache<List<MacCmsClient.Category>> categories = new BoundedTtlCache<>(128);
    final BoundedTtlCache<MacCmsClient.PageResult> latest = new BoundedTtlCache<>(256);
    final BoundedTtlCache<CinemaAggregationService.SearchResponse> search = new BoundedTtlCache<>(256);
    final BoundedTtlCache<SingleSourceCacheEntry> sourceSearch = new BoundedTtlCache<>(2048);
    final BoundedTtlCache<MacCmsClient.VodDetail> detail = new BoundedTtlCache<>(512);

    synchronized long currentGeneration() {
        return generation;
    }

    synchronized <V> void putIfCurrent(BoundedTtlCache<V> target, String key, V value, long ttlMillis, long expectedGen) {
        if (generation == expectedGen) {
            target.put(key, value, ttlMillis);
        }
    }

    synchronized void invalidateAllMacCms() {
        generation++;
        categories.invalidatePrefix("");
        latest.invalidatePrefix("");
        search.invalidatePrefix("");
        sourceSearch.invalidatePrefix("");
        detail.invalidatePrefix("");
    }
}
