package com.mangashelf.config;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSession;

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

    @Test
    void executeHttpClassifiesStatusCodesAndProtectsHalfOpenProbes() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-03T12:00:00Z"));
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        ProviderResilienceGuard guard = new ProviderResilienceGuard(
                metrics, true, 4, 2, Duration.ofSeconds(20), Duration.ofMillis(200), clock);

        // 404 / 403 非 429 的 4xx 不触发断路且原样返回响应
        for (int status : new int[]{400, 403, 404, 410}) {
            HttpResponse<String> r = guard.executeHttp("copymanga", "detail", () -> stubResponse(status, "err"));
            assertEquals(status, r.statusCode());
        }
        assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("copymanga"));
        assertEquals(4.0, metrics.counter("mangashelf.provider.calls.total",
                "provider", "copymanga", "operation", "detail", "outcome", "client_error").count());

        // 连续 429 与 503 记为上游故障并打开断路器，同时保留原始响应返回给调用方
        assertEquals(429, guard.executeHttp("copymanga", "detail", () -> stubResponse(429, "slow down")).statusCode());
        assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("copymanga"));
        assertEquals(503, guard.executeHttp("copymanga", "detail", () -> stubResponse(503, "down")).statusCode());
        assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("copymanga"));

        // 熔断期快速失败
        assertEquals("CIRCUIT_OPEN", assertThrows(ProviderUnavailableException.class,
                () -> guard.executeHttp("copymanga", "detail", () -> stubResponse(200, "ok"))).getReason());

        // 冷却后进入 HALF_OPEN：404 不得误闭合也不得锁死半开探针
        clock.advance(Duration.ofSeconds(21));
        assertEquals(ProviderResilienceGuard.CircuitState.HALF_OPEN, guard.circuitState("copymanga"));
        assertEquals(404, guard.executeHttp("copymanga", "detail", () -> stubResponse(404, "missing")).statusCode());
        assertEquals(ProviderResilienceGuard.CircuitState.HALF_OPEN, guard.circuitState("copymanga"));

        // 半开探针收到 429 重新熔断 OPEN
        assertEquals(429, guard.executeHttp("copymanga", "detail", () -> stubResponse(429, "limit")).statusCode());
        assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("copymanga"));

        // 再次冷却后 200 恢复 CLOSED
        clock.advance(Duration.ofSeconds(21));
        assertEquals(200, guard.executeHttp("copymanga", "detail", () -> stubResponse(200, "recovered")).statusCode());
        assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("copymanga"));
    }

    @Test
    void halfOpenProbeThrowingErrorReleasesProbeSlotInsteadOfLockingForever() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-03T12:00:00Z"));
        ProviderResilienceGuard guard = new ProviderResilienceGuard(
                null, true, 2, 1, Duration.ofSeconds(10), Duration.ofMillis(100), clock);

        // 先打开断路器
        assertThrows(IOException.class, () -> guard.execute("err-src", "op", () -> {
            throw new IOException("down");
        }));
        assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("err-src"));

        // 冷却后半开探针抛出 Error（非 Exception），必须释放探针位
        clock.advance(Duration.ofSeconds(11));
        assertThrows(AssertionError.class, () -> guard.execute("err-src", "op", () -> {
            throw new AssertionError("simulated fatal error");
        }));
        assertEquals(ProviderResilienceGuard.CircuitState.HALF_OPEN, guard.circuitState("err-src"));

        // 后续请求仍可进入半开探针并成功恢复 CLOSED
        assertEquals("ok", guard.execute("err-src", "op", () -> "ok"));
        assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("err-src"));
    }

    @Test
    void staleClosedRequestCannotResetNewlyOpenedCircuit() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-03T12:00:00Z"));
        ProviderResilienceGuard guard = new ProviderResilienceGuard(
                null, true, 4, 2, Duration.ofSeconds(30), Duration.ofMillis(200), clock);

        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            // 请求 A 在 CLOSED 周期内进入并慢返回 200
            Future<HttpResponse<String>> staleSuccess = pool.submit(() -> guard.executeHttp("race-src", "get", () -> {
                slowEntered.countDown();
                assertTrue(releaseSlow.await(5, TimeUnit.SECONDS));
                return stubResponse(200, "late-ok");
            }));
            assertTrue(slowEntered.await(2, TimeUnit.SECONDS));

            // 同期两个快失败请求将断路器打成 OPEN
            assertEquals(503, guard.executeHttp("race-src", "get", () -> stubResponse(503, "err")).statusCode());
            assertEquals(503, guard.executeHttp("race-src", "get", () -> stubResponse(503, "err")).statusCode());
            assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("race-src"));

            // 放行旧周期迟到的 200，不得抹除 OPEN 状态
            releaseSlow.countDown();
            assertEquals(200, staleSuccess.get(3, TimeUnit.SECONDS).statusCode());
            assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("race-src"));
        }
    }

    @Test
    void executeHttpWhenDisabledBypassesCircuitAndStillRecordsMetrics() throws Exception {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        ProviderResilienceGuard bypassed = new ProviderResilienceGuard(
                metrics, false, 1, 1, Duration.ofSeconds(30), Duration.ofMillis(50), Clock.systemUTC());
        assertEquals(503, bypassed.executeHttp("off-src", "op", () -> stubResponse(503, "err")).statusCode());
        assertEquals(200, bypassed.executeHttp("off-src", "op", () -> stubResponse(200, "ok")).statusCode());
        assertEquals(1.0, metrics.counter("mangashelf.provider.calls.total",
                "provider", "off-src", "operation", "op", "outcome", "upstream_5xx").count());
        assertEquals(1.0, metrics.counter("mangashelf.provider.calls.total",
                "provider", "off-src", "operation", "op", "outcome", "success").count());
    }

    private static HttpResponse<String> stubResponse(int status, String body) {
        return new HttpResponse<>() {
            @Override public int statusCode() { return status; }
            @Override public HttpRequest request() { return HttpRequest.newBuilder(URI.create("http://127.0.0.1/")).build(); }
            @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
            @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
            @Override public String body() { return body; }
            @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
            @Override public URI uri() { return URI.create("http://127.0.0.1/"); }
            @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
        };
    }
}
