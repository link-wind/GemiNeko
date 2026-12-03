package com.mangashelf.config;

/** 跨实例的 L1 缓存失效通知。 */
public record HotspotCacheInvalidationMessage(
        String originInstanceId, String key, String prefix, boolean clearAll, String traceId) {}
