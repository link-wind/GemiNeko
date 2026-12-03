package com.mangashelf.external.provider;

import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** 小容量本地缓存。只串行化驱逐和写入，回源在锁外执行。 */
public final class BoundedTtlCache<V> {

    private record Entry<V>(V value, long expiresAt) {}

    private final int capacity;
    private final ConcurrentHashMap<String, Entry<V>> entries = new ConcurrentHashMap<>();

    public BoundedTtlCache(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("缓存容量必须为正整数: " + capacity);
        }
        this.capacity = capacity;
    }

    public V get(String key) {
        if (key == null) return null;
        Entry<V> entry = entries.get(key);
        if (entry == null) return null;
        if (entry.expiresAt() > System.currentTimeMillis()) {
            return entry.value();
        }
        entries.remove(key, entry);
        return null;
    }

    public synchronized void put(String key, V value, long ttlMillis) {
        Objects.requireNonNull(key, "cache key");
        Objects.requireNonNull(value, "cache value");
        if (ttlMillis <= 0) {
            entries.remove(key);
            return;
        }
        long now = System.currentTimeMillis();
        if (entries.size() >= capacity && !entries.containsKey(key)) {
            entries.values().removeIf(entry -> entry.expiresAt() <= now);
            if (entries.size() >= capacity) {
                entries.entrySet().stream()
                        .min(Comparator.comparingLong(entry -> entry.getValue().expiresAt()))
                        .map(Map.Entry::getKey)
                        .ifPresent(entries::remove);
            }
        }
        entries.put(key, new Entry<>(value, now + ttlMillis));
    }

    public synchronized void invalidatePrefix(String prefix) {
        if (prefix == null) return;
        entries.keySet().removeIf(key -> key.startsWith(prefix));
    }
}
