package com.mangashelf.config;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 本地故障桩验证按源隔离的韧性网关（Wave 2-B）：
 * 1) 断路器三态转换：CLOSED -> 连续失败达阈值 OPEN 快失败 -> 冷却到期 HALF_OPEN 探测 -> 成功恢复 CLOSED / 失败重回 OPEN；
 * 2) Bulkhead 故障隔离：慢源占满自身并发配额并触发 BULKHEAD_REJECTED 时，健康源保持低延迟正常通过；
 * 3) 4xx 业务异常不触发断路，5xx/IO 异常计入上游故障；
 * 4) 回滚开关 enabled=false 时旁路断路与并发限制。
 */
class ProviderResilienceGuardTest {

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        void advance(Duration d) {
            now.updateAndGet(t -> t.plus(d));
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    @Test
    void circuitOpensAfterConsecutiveFailuresAndRecoversViaHalfOpenProbe() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-02T12:00:00Z"));
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        ProviderResilienceGuard guard = new ProviderResilienceGuard(
                metrics, true, 4, 2, Duration.ofSeconds(30), Duration.ofMillis(200), clock);

        // 连续 2 次上游 IO 故障 → 断路器打开
        assertThrows(IOException.class, () -> guard.execute("bangumi", "calendar", () -> {
            throw new IOException("upstream reset");
        }));
        assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("bangumi"));

        assertThrows(IOException.class, () -> guard.execute("bangumi", "calendar", () -> {
            throw new IOException("upstream timeout");
        }));
        assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("bangumi"));

        // 冷却期内直接快速失败，不触达上游
        ProviderUnavailableException openEx = assertThrows(ProviderUnavailableException.class,
                () -> guard.execute("bangumi", "calendar", () -> "should-not-run"));
        assertEquals("CIRCUIT_OPEN", openEx.getReason());
        assertEquals(503, openEx.getStatus());
        assertEquals(1.0, metrics.counter("mangashelf.provider.calls.total",
                "provider", "bangumi", "operation", "calendar", "outcome", "circuit_open").count());

        // 推进时钟越过冷却期 → HALF_OPEN 探测成功 → 恢复 CLOSED
        clock.advance(Duration.ofSeconds(31));
        assertEquals(ProviderResilienceGuard.CircuitState.HALF_OPEN, guard.circuitState("bangumi"));
        String ok = guard.execute("bangumi", "calendar", () -> "recovered");
        assertEquals("recovered", ok);
        assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("bangumi"));
    }

    @Test
    void slowProviderBulkheadSaturationNeverBlocksHealthyProvider() throws Exception {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        ProviderResilienceGuard guard = new ProviderResilienceGuard(
                metrics, true, 1, 5, Duration.ofSeconds(30), Duration.ofMillis(120), Clock.systemUTC());

        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> slowCall = pool.submit(() -> guard.execute("slow-source", "fetch", () -> {
                slowEntered.countDown();
                releaseSlow.await(5, TimeUnit.SECONDS);
                return "slow-done";
            }));
            assertTrue(slowEntered.await(2, TimeUnit.SECONDS));

            // 同一个慢源的第二个并发请求触发 BULKHEAD_REJECTED
            ProviderUnavailableException rejected = assertThrows(ProviderUnavailableException.class,
                    () -> guard.execute("slow-source", "fetch", () -> "excess"));
            assertEquals("BULKHEAD_REJECTED", rejected.getReason());

            // 健康源完全不受慢源配额耗尽影响，毫秒级通过
            long start = System.nanoTime();
            String healthy = guard.execute("healthy-source", "fetch", () -> "healthy-ok");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertEquals("healthy-ok", healthy);
            assertTrue(elapsedMs < 500, "健康源不应被慢源阻塞，实际耗时 " + elapsedMs + "ms");

            releaseSlow.countDown();
            assertEquals("slow-done", slowCall.get(3, TimeUnit.SECONDS));
        }

        assertEquals(1.0, metrics.counter("mangashelf.provider.calls.total",
                "provider", "slow-source", "operation", "fetch", "outcome", "bulkhead_rejected").count());
        assertEquals(1.0, metrics.counter("mangashelf.provider.calls.total",
                "provider", "healthy-source", "operation", "fetch", "outcome", "success").count());
    }

    @Test
    void client4xxErrorsDoNotTripCircuitAndDisabledSwitchBypassesGuard() throws Exception {
        ProviderResilienceGuard guard = new ProviderResilienceGuard(
                null, true, 2, 2, Duration.ofSeconds(30), Duration.ofMillis(100), Clock.systemUTC());

        for (int i = 0; i < 4; i++) {
            assertThrows(ApiException.class, () -> guard.execute("anilist", "query", () -> {
                throw new ApiException(404, "NOT_FOUND", "missing");
            }));
        }
        assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("anilist"));

        ProviderResilienceGuard bypassed = new ProviderResilienceGuard(
                null, false, 1, 1, Duration.ofSeconds(30), Duration.ofMillis(50), Clock.systemUTC());
        assertThrows(IOException.class, () -> bypassed.execute("bangumi", "get", () -> {
            throw new IOException("boom");
        }));
        assertEquals("ok", bypassed.execute("bangumi", "get", () -> "ok"));
    }
}
