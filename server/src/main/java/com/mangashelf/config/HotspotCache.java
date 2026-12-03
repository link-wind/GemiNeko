package com.mangashelf.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 轻量进程内热点只读缓存（benchmark-db-and-hotspot-cache）：
 * - 有界容量（默认 256 槽）、显式 TTL、同 Key 并发回源合并（防缓存击穿）
 * - 支持主动失效（invalidate / invalidatePrefix）与开关控制（用于压测 A/B 对照）
 * - 暴露 Micrometer 指标 mangashelf.hotspot.cache.requests{name,result=hit|miss}
 */
@Component
public class HotspotCache {

    private static final Logger log = LoggerFactory.getLogger(HotspotCache.class);

    private record Entry(Object value, long expiresAtNanos) {
        boolean alive(long now) {
            return now < expiresAtNanos;
        }
    }

    private final boolean enabled;
    private final int maxEntries;
    private final MeterRegistry registry;
    private final HotspotCacheBroadcaster broadcaster;
    private final String instanceId = UUID.randomUUID().toString();
    private final ConcurrentHashMap<String, Entry> store = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<Object>> inflight = new ConcurrentHashMap<>();
    private final Object mutationLock = new Object();

    @Autowired
    public HotspotCache(
            @Value("${mangashelf.hotspot-cache.enabled:true}") boolean enabled,
            @Value("${mangashelf.hotspot-cache.max-entries:256}") int maxEntries,
            ObjectProvider<MeterRegistry> registry,
            ObjectProvider<HotspotCacheBroadcaster> broadcaster) {
        this(enabled, maxEntries, registry.getIfAvailable(), broadcaster.getIfAvailable());
    }

    HotspotCache(boolean enabled, int maxEntries, MeterRegistry registry, HotspotCacheBroadcaster broadcaster) {
        this.enabled = enabled;
        this.maxEntries = Math.max(16, maxEntries);
        this.registry = registry;
        this.broadcaster = broadcaster;
    }

    HotspotCache(boolean enabled, int maxEntries) {
        this(enabled, maxEntries, null);
    }

    public HotspotCache(boolean enabled, int maxEntries, MeterRegistry registry) {
        this(enabled, maxEntries, registry, null);
    }

    public String instanceId() {
        return instanceId;
    }

    public boolean isEnabled() {
        return enabled;
    }

    @SuppressWarnings("unchecked")
    public <T> T getOrLoad(String metricName, String key, Duration ttl, Supplier<T> loader) {
        if (!enabled) {
            return loader.get();
        }
        long now = System.nanoTime();
        Entry hit = store.get(key);
        if (hit != null && hit.alive(now)) {
            record(metricName, "hit");
            return (T) hit.value();
        }

        // 单 Key 并发回源合并：失效、解除旧 flight 与按 flight 身份提交共享同步边界，DB 回源保留在锁外
        CompletableFuture<Object> created = null;
        CompletableFuture<Object> existing;
        synchronized (mutationLock) {
            Entry recheck = store.get(key);
            if (recheck != null && recheck.alive(System.nanoTime())) {
                record(metricName, "hit");
                return (T) recheck.value();
            }
            existing = inflight.get(key);
            if (existing == null) {
                created = new CompletableFuture<>();
                inflight.put(key, created);
            }
        }
        if (existing != null) {
            Object value = existing.join();
            record(metricName, "hit");
            return (T) value;
        }

        record(metricName, "miss");
        try {
            T loaded = loader.get();
            synchronized (mutationLock) {
                if (inflight.get(key) == created) {
                    long commitNow = System.nanoTime();
                    if (store.size() >= maxEntries) {
                        evictExpiredOrOldest(commitNow);
                    }
                    store.put(key, new Entry(loaded, commitNow + ttl.toNanos()));
                    inflight.remove(key, created);
                }
            }
            created.complete(loaded);
            return loaded;
        } catch (Throwable t) {
            synchronized (mutationLock) {
                inflight.remove(key, created);
            }
            created.completeExceptionally(t);
            if (t instanceof RuntimeException re) throw re;
            throw new IllegalStateException(t);
        }
    }

    public void invalidate(String key) {
        invalidateLocal(key);
        publishInvalidation(key, null, false);
    }

    public void invalidatePrefix(String prefix) {
        invalidatePrefixLocal(prefix);
        publishInvalidation(null, prefix, false);
    }

    public void clear() {
        clearLocal();
        publishInvalidation(null, null, true);
    }

    public void invalidateLocal(String key) {
        if (key == null) return;
        synchronized (mutationLock) {
            store.remove(key);
            inflight.remove(key);
        }
    }

    public void invalidatePrefixLocal(String prefix) {
        if (prefix == null) return;
        synchronized (mutationLock) {
            store.keySet().removeIf(k -> k.startsWith(prefix));
            inflight.keySet().removeIf(k -> k.startsWith(prefix));
        }
    }

    public void clearLocal() {
        synchronized (mutationLock) {
            store.clear();
            inflight.clear();
        }
    }

    public void applyRemoteInvalidation(HotspotCacheInvalidationMessage message) {
        if (message == null || message.originInstanceId() == null || message.originInstanceId().isBlank()) {
            recordInvalidRemoteMessage();
            return;
        }
        if (instanceId.equals(message.originInstanceId())) {
            recordBroadcast("receive", "self_skip");
            return;
        }
        boolean hasClear = message.clearAll();
        boolean hasPrefixField = message.prefix() != null;
        boolean hasKeyField = message.key() != null;
        boolean hasValidPrefix = hasPrefixField && !message.prefix().isBlank();
        boolean hasValidKey = hasKeyField && !message.key().isBlank();
        int activeScopes = (hasClear ? 1 : 0) + (hasValidPrefix ? 1 : 0) + (hasValidKey ? 1 : 0);
        if (activeScopes != 1
                || (hasPrefixField && !hasValidPrefix)
                || (hasKeyField && !hasValidKey)) {
            log.warn("忽略畸形缓存失效广播消息（origin={}）", message.originInstanceId());
            recordInvalidRemoteMessage();
            return;
        }
        if (hasClear) {
            clearLocal();
        } else if (hasValidPrefix) {
            invalidatePrefixLocal(message.prefix());
        } else {
            invalidateLocal(message.key());
        }
        recordBroadcast("receive", "ok");
    }

    public void recordInvalidRemoteMessage() {
        recordBroadcast("receive", "invalid");
    }

    private void publishInvalidation(String key, String prefix, boolean clearAll) {
        if (broadcaster == null) return;
        try {
            broadcaster.publish(new HotspotCacheInvalidationMessage(instanceId, key, prefix, clearAll,
                    TraceContext.currentTraceId()));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.warn("缓存失效广播队列已满，已丢弃本次跨实例广播（本地已清理）");
            recordBroadcast("publish", "dropped");
            return;
        } catch (Exception e) {
            log.warn("缓存失效广播发送失败（{}）", e.getClass().getSimpleName());
            recordBroadcast("publish", "error");
            return;
        }
        recordBroadcast("publish", "ok");
    }

    private void recordBroadcast(String direction, String result) {
        if (registry == null) return;
        registry.counter("mangashelf.hotspot.cache.broadcast", "direction", direction, "result", result).increment();
    }

    public int size() {
        return store.size();
    }

    private void evictExpiredOrOldest(long now) {
        store.entrySet().removeIf(e -> !e.getValue().alive(now));
        if (store.size() >= maxEntries) {
            String oldestKey = null;
            long oldestExpiry = Long.MAX_VALUE;
            for (var e : store.entrySet()) {
                if (e.getValue().expiresAtNanos() < oldestExpiry) {
                    oldestExpiry = e.getValue().expiresAtNanos();
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey != null) {
                store.remove(oldestKey);
            }
        }
    }

    private void record(String metricName, String result) {
        if (registry == null) return;
        Counter.builder("mangashelf.hotspot.cache.requests")
                .tag("name", metricName)
                .tag("result", result)
                .register(registry)
                .increment();
    }
}
