package com.mangashelf.config;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 热点缓存单测：TTL、主动失效、击穿并发合并、关闭开关透传与 Micrometer 指标。 */
class HotspotCacheTest {

    @Test
    void concurrentMissesCoalesceIntoSingleBackendLoad() throws Exception {
        var registry = new SimpleMeterRegistry();
        var cache = new HotspotCache(true, 64, registry);
        AtomicInteger loads = new AtomicInteger(0);
        CountDownLatch insideLoader = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);

        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return cache.getOrLoad("calendar", "calendar", Duration.ofSeconds(30), () -> {
                        int n = loads.incrementAndGet();
                        insideLoader.countDown();
                        try { releaseLoader.await(); } catch (InterruptedException ignored) {}
                        return "snapshot-" + n;
                    });
                }));
            }
            ready.await();
            start.countDown();
            insideLoader.await();
            Thread.sleep(30);
            releaseLoader.countDown();

            for (Future<String> f : futures) {
                assertEquals("snapshot-1", f.get());
            }
        }
        assertEquals(1, loads.get(), "高并发同 Key 穿透时必须合并为单次回源");
        assertEquals(1.0, registry.get("mangashelf.hotspot.cache.requests")
                .tag("name", "calendar").tag("result", "miss").counter().count());
        assertEquals(threads - 1.0, registry.get("mangashelf.hotspot.cache.requests")
                .tag("name", "calendar").tag("result", "hit").counter().count());
    }

    @Test
    void invalidatePrefixAndDisabledModeWorkAsExpected() {
        var cache = new HotspotCache(true, 16);
        AtomicInteger seq = new AtomicInteger(0);
        assertEquals(1, cache.getOrLoad("cat", "catalog-page:1", Duration.ofSeconds(30), seq::incrementAndGet));
        assertEquals(1, cache.getOrLoad("cat", "catalog-page:1", Duration.ofSeconds(30), seq::incrementAndGet));
        cache.invalidatePrefix("catalog-");
        assertEquals(2, cache.getOrLoad("cat", "catalog-page:1", Duration.ofSeconds(30), seq::incrementAndGet));

        var disabled = new HotspotCache(false, 16);
        assertEquals(3, disabled.getOrLoad("cat", "k", Duration.ofSeconds(30), seq::incrementAndGet));
        assertEquals(4, disabled.getOrLoad("cat", "k", Duration.ofSeconds(30), seq::incrementAndGet));
    }

    @Test
    void invalidationBroadcastsOnlyFromTheOrigin() {
        var registry = new SimpleMeterRegistry();
        var sent = new ArrayList<HotspotCacheInvalidationMessage>();
        var origin = new HotspotCache(true, 16, registry, sent::add);
        var peer = new HotspotCache(true, 16, registry, message -> fail("远端消息不应重发"));

        load(origin, "calendar:1");
        load(peer, "calendar:1");
        load(peer, "calendar_seasons");
        load(peer, "other");
        origin.invalidate("calendar:1");
        assertEquals(0, origin.size());
        load(origin, "calendar:1");
        origin.applyRemoteInvalidation(sent.getFirst());
        assertEquals(1, origin.size());
        peer.applyRemoteInvalidation(sent.getFirst());
        assertEquals(2, peer.size());

        origin.invalidatePrefix("calendar");
        peer.applyRemoteInvalidation(sent.getLast());
        assertEquals(1, peer.size());

        origin.clear();
        peer.applyRemoteInvalidation(sent.getLast());
        assertEquals(0, peer.size());
        assertEquals(3, sent.size());
        assertEquals(origin.instanceId(), sent.getFirst().originInstanceId());
        assertEquals(3, broadcasts(registry, "publish", "ok"));
        assertEquals(3, broadcasts(registry, "receive", "ok"));
        assertEquals(1, broadcasts(registry, "receive", "self_skip"));

        load(origin, "local:1");
        load(origin, "local:2");
        load(origin, "other");
        origin.invalidateLocal("local:1");
        assertEquals(2, origin.size());
        origin.invalidatePrefixLocal("local:");
        assertEquals(1, origin.size());
        origin.clearLocal();
        assertEquals(0, origin.size());
        assertEquals(3, sent.size());
    }

    @Test
    void publishFailureStillInvalidatesLocalCacheAndRecordsError() {
        var registry = new SimpleMeterRegistry();
        var cache = new HotspotCache(true, 16, registry, message -> {
            throw new IllegalStateException("RabbitMQ unavailable");
        });
        load(cache, "k");
        assertDoesNotThrow(() -> cache.invalidate("k"));
        assertEquals(0, cache.size());
        assertEquals(1, broadcasts(registry, "publish", "error"));
    }

    @Test
    void invalidationDuringInflightLoadPreventsStaleWriteback() throws Exception {
        var cache = new HotspotCache(true, 16);
        var oldEntered = new CountDownLatch(1);
        var releaseOld = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<String> staleLoad = pool.submit(() ->
                    cache.getOrLoad("cat", "catalog-page:1", Duration.ofMinutes(1), () -> {
                        oldEntered.countDown();
                        try { releaseOld.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        return "stale-old";
                    }));

            assertTrue(oldEntered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            cache.invalidatePrefix("catalog-");

            String fresh = cache.getOrLoad("cat", "catalog-page:1", Duration.ofMinutes(1), () -> "fresh-new");
            assertEquals("fresh-new", fresh);

            releaseOld.countDown();
            assertEquals("stale-old", staleLoad.get(2, java.util.concurrent.TimeUnit.SECONDS));

            assertEquals("fresh-new",
                    cache.getOrLoad("cat", "catalog-page:1", Duration.ofMinutes(1), () -> "unexpected-reload"),
                    "失效前启动的旧回源完成后绝不能覆盖新值");
        }
    }

    @Test
    void malformedRemoteInvalidationMessagesAreRejectedWithoutClearingCache() {
        var registry = new SimpleMeterRegistry();
        var cache = new HotspotCache(true, 16, registry);
        load(cache, "catalog-page:1");
        load(cache, "calendar:1");

        cache.applyRemoteInvalidation(null);
        cache.applyRemoteInvalidation(new HotspotCacheInvalidationMessage("", "catalog-page:1", null, false, null));
        cache.applyRemoteInvalidation(new HotspotCacheInvalidationMessage("peer-1", null, "", false, null));
        cache.applyRemoteInvalidation(new HotspotCacheInvalidationMessage("peer-1", "   ", null, false, null));
        cache.applyRemoteInvalidation(new HotspotCacheInvalidationMessage("peer-1", "catalog-page:1", "calendar", false, null));
        cache.applyRemoteInvalidation(new HotspotCacheInvalidationMessage("peer-1", null, null, false, null));

        assertEquals(2, cache.size(), "畸形广播消息绝不能清空或误删缓存");
        assertEquals(6, broadcasts(registry, "receive", "invalid"));
    }

    @Test
    void stalledBrokerBroadcasterNeverBlocksCallerAndDropsOverflow() throws Exception {
        var registry = new SimpleMeterRegistry();
        var brokerEntered = new CountDownLatch(1);
        var releaseBroker = new CountDownLatch(1);
        var rabbit = org.mockito.Mockito.mock(org.springframework.amqp.rabbit.core.RabbitTemplate.class);
        org.mockito.Mockito.doAnswer(inv -> {
            brokerEntered.countDown();
            releaseBroker.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return null;
        }).when(rabbit).convertAndSend(
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(Object.class));

        var broadcaster = new RabbitHotspotCacheBroadcaster(rabbit, registry, 1);
        try {
            var cache = new HotspotCache(true, 16, registry, broadcaster);
            load(cache, "k1");
            assertTimeout(Duration.ofMillis(500), () -> {
                cache.invalidate("k1");
                assertTrue(brokerEntered.await(1, java.util.concurrent.TimeUnit.SECONDS));
                cache.invalidate("k2"); // 占满容量 1 的队列
                cache.invalidate("k3"); // 队列满时立即丢弃不阻塞
                return null;
            });
            assertEquals(0, cache.size());
            assertEquals(2, broadcasts(registry, "publish", "ok"));
            assertEquals(1, broadcasts(registry, "publish", "dropped"));
        } finally {
            releaseBroker.countDown();
            broadcaster.shutdown();
        }
    }

    private static double broadcasts(SimpleMeterRegistry registry, String direction, String result) {
        return registry.get("mangashelf.hotspot.cache.broadcast")
                .tags("direction", direction, "result", result).counter().count();
    }

    private static void load(HotspotCache cache, String key) {
        cache.getOrLoad("test", key, Duration.ofMinutes(1), () -> key);
    }
}
