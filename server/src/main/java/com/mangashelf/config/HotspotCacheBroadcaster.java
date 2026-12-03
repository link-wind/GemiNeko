package com.mangashelf.config;

@FunctionalInterface
public interface HotspotCacheBroadcaster {
    void publish(HotspotCacheInvalidationMessage message);
}
