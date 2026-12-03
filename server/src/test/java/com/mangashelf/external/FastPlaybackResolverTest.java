package com.mangashelf.external;

import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.ProviderResilienceGuard;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** API 层直链识别、MacCMS player_aaaa 同步秒解与签名缓存新鲜窗口单测。 */
class FastPlaybackResolverTest {

    private ExternalHttpClients httpClients;
    private FastPlaybackResolver resolver;

    @BeforeEach
    void setUp() {
        httpClients = new ExternalHttpClients();
        resolver = new FastPlaybackResolver(httpClients);
    }

    @AfterEach
    void tearDown() {
        httpClients.close();
    }

    @Test
    void detectsDirectVideoUrlsAccurately() {
        assertEquals("hls", FastPlaybackResolver.directVideoKind("https://v.lzcdn.com/2026/index.m3u8"));
        assertEquals("mp4", FastPlaybackResolver.directVideoKind("https://cdn.example.com/v/ep1.mp4?Expires=1999999999"));
        assertNull(FastPlaybackResolver.directVideoKind("https://www.7sefun.top/vodplay/26976-1-1.html"));
        assertNull(FastPlaybackResolver.directVideoKind("javascript:alert(1)"));
    }

    @Test
    void decodesMacCmsPlayerAaaaEncryptModes() {
        String mp4 = "https://mao6.example.top/d/file/第01集.mp4";
        String enc2 = Base64.getEncoder().encodeToString(
                URLEncoder.encode(mp4, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8));
        String html = "<script>var player_aaaa={\"encrypt\":2,\"url\":\"" + enc2 + "\"}</script>";
        assertEquals(mp4, FastPlaybackResolver.extractMacCmsPlayerUrl(html));
    }

    @Test
    void resolvesMacCmsPageAndSingleRedirectOverLocalHttp() throws Exception {
        String finalCdn = "https://cdn.example.com/FAMILYCLOUD/ep1.mp4?Expires=1999999999";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/vodplay/1-1-1.html", ex -> {
            String target = "http://127.0.0.1:" + port + "/d/ep1.mp4";
            String enc = Base64.getEncoder().encodeToString(
                    URLEncoder.encode(target, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8));
            byte[] body = ("<script>var player_aaaa={\"encrypt\":2,\"url\":\"" + enc + "\"}</script>")
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/d/ep1.mp4", ex -> {
            ex.getResponseHeaders().add("Location", finalCdn);
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.start();
        try {
            var resolved = resolver.tryResolveMacCms(
                    "http://127.0.0.1:" + port + "/vodplay/1-1-1.html", null, null);
            assertTrue(resolved.isPresent());
            assertEquals("mp4", resolved.get().playKind());
            assertEquals(finalCdn, resolved.get().playUrl());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void stalledResponseBodyCannotExceedTheSharedBudget() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/slow", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().write(65);
                exchange.getResponseBody().flush();
                release.await(12, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/slow";
            assertTimeout(Duration.ofSeconds(9),
                    () -> assertTrue(resolver.tryResolveMacCms(url, null, null).isEmpty()));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void headAndPageUpstreamErrorsOpenCircuitWithoutAnotherHttpRequest() throws Exception {
        var guard = new ProviderResilienceGuard(null, true, 1, 2, 30, 1500);
        var requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/head-failure", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                byte[] body = ("<script>player_aaaa={\"url\":\"" + base + "/video.mp4\"}</script>")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        for (String path : new String[]{"/video.mp4", "/page-failure"}) {
            server.createContext(path, exchange -> {
                try (exchange) {
                    requests.incrementAndGet();
                    exchange.sendResponseHeaders(503, -1);
                }
            });
        }
        server.start();
        try {
            String provider = FastPlaybackResolver.providerKey(base);
            assertEquals("playback:127.0.0.1", provider);
            for (String path : new String[]{"/head-failure", "/page-failure"}) {
                assertTrue(resolver.tryResolveMacCms(base + path, null, null,
                        System.nanoTime() + Duration.ofSeconds(2).toNanos(), guard, provider).isEmpty());
            }
            assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState(provider));
            assertEquals(3, requests.get());
            assertTimeout(Duration.ofMillis(500), () -> assertTrue(resolver.tryResolveMacCms(
                    base + "/page-failure", null, null, System.nanoTime() + Duration.ofSeconds(6).toNanos(),
                    guard, provider).isEmpty()));
            assertEquals(3, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void shortCallerBudgetTimeoutDoesNotTripHealthyProviderCircuit() throws Exception {
        var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var meteredGuard = createGuard(registry, 4, 2, 30);
        String finalMp4 = "https://cdn.example.com/healthy/ep1.mp4";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/healthy", exchange -> {
            try (exchange) {
                Thread.sleep(80);
                String localTarget = base + "/d/ep1.mp4";
                byte[] body = ("<script>player_aaaa={\"url\":\"" + localTarget + "\"}</script>")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.createContext("/d/ep1.mp4", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("Location", finalMp4);
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.start();
        try {
            String provider = FastPlaybackResolver.providerKey(base);
            for (int i = 0; i < 4; i++) {
                assertTrue(resolver.tryResolveMacCms(base + "/healthy", null, null,
                        System.nanoTime() + Duration.ofMillis(25).toNanos(), meteredGuard, provider).isEmpty());
            }
            assertEquals(com.mangashelf.config.ProviderResilienceGuard.CircuitState.CLOSED,
                    meteredGuard.circuitState(provider), "短剩余总预算超时不得误熔断健康源");
            assertEquals(4.0, registry.get("mangashelf.provider.calls.total")
                    .tag("provider", provider).tag("outcome", "budget_exhausted").counter().count());

            var normal = resolver.tryResolveMacCms(base + "/healthy", null, null,
                    System.nanoTime() + Duration.ofSeconds(5).toNanos(), meteredGuard, provider);
            assertTrue(normal.isPresent());
            assertEquals(finalMp4, normal.get().playUrl());
        } finally {
            server.stop(0);
            ((java.util.concurrent.ExecutorService) server.getExecutor()).shutdownNow();
        }
    }

    @Test
    void halfOpen403And429DoNotFalselyCloseCircuit() throws Exception {
        var statusToReturn = new java.util.concurrent.atomic.AtomicInteger(503);
        var clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        var fixedClock = new java.time.Clock() {
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(clock.get()); }
        };
        var ctor = com.mangashelf.config.ProviderResilienceGuard.class.getDeclaredConstructor(
                io.micrometer.core.instrument.MeterRegistry.class, boolean.class, int.class, int.class,
                Duration.class, Duration.class, java.time.Clock.class);
        ctor.setAccessible(true);
        var guard = ctor.newInstance(null, true, 4, 1, Duration.ofSeconds(10), Duration.ofMillis(500), fixedClock);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/ep", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(statusToReturn.get(), -1);
            }
        });
        server.start();
        try {
            String provider = FastPlaybackResolver.providerKey(base);
            // 1. 503 触发熔断 OPEN
            assertTrue(resolver.tryResolveMacCms(base + "/ep", null, null,
                    System.nanoTime() + Duration.ofSeconds(2).toNanos(), guard, provider).isEmpty());
            assertEquals(com.mangashelf.config.ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState(provider));

            // 2. 冷却后进入 HALF_OPEN，返回 403 不应错误关闭断路器
            clock.addAndGet(10_001L);
            assertEquals(com.mangashelf.config.ProviderResilienceGuard.CircuitState.HALF_OPEN, guard.circuitState(provider));
            statusToReturn.set(403);
            assertTrue(resolver.tryResolveMacCms(base + "/ep", null, null,
                    System.nanoTime() + Duration.ofSeconds(2).toNanos(), guard, provider).isEmpty());
            assertEquals(com.mangashelf.config.ProviderResilienceGuard.CircuitState.HALF_OPEN, guard.circuitState(provider),
                    "半开探针收到 403 不应误判成功关闭断路器");

            // 3. 半开探针收到 429（上游限流）应重新熔断 OPEN
            statusToReturn.set(429);
            assertTrue(resolver.tryResolveMacCms(base + "/ep", null, null,
                    System.nanoTime() + Duration.ofSeconds(2).toNanos(), guard, provider).isEmpty());
            assertEquals(com.mangashelf.config.ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState(provider),
                    "半开探针收到 429 应重新熔断");
        } finally {
            server.stop(0);
        }
    }

    private static com.mangashelf.config.ProviderResilienceGuard createGuard(
            io.micrometer.core.instrument.MeterRegistry registry, int maxConc, int threshold, long openSeconds)
            throws Exception {
        var ctor = com.mangashelf.config.ProviderResilienceGuard.class.getDeclaredConstructor(
                io.micrometer.core.instrument.MeterRegistry.class, boolean.class, int.class, int.class,
                Duration.class, Duration.class, java.time.Clock.class);
        ctor.setAccessible(true);
        return ctor.newInstance(registry, true, maxConc, threshold,
                Duration.ofSeconds(openSeconds), Duration.ofMillis(500), java.time.Clock.systemUTC());
    }

    @Test
    void appliesTieredFreshnessWindowForSignedVsUnsignedUrls() {
        Instant now = Instant.ofEpochSecond(1_700_000_000L);
        String signed = "https://cdn.example.com/a.mp4?Expires=1700007200&Signature=x";
        String unsigned = "https://cdn.example.com/a.m3u8?t=short";

        // 30 分钟前解析的带 Expires 签名直链（距过期还有 2 小时）仍应新鲜复用
        assertTrue(ExternalService.isResolvedFresh(signed, now.minusSeconds(1800), now));
        // 超过 60 分钟上限则强制刷新
        assertFalse(ExternalService.isResolvedFresh(signed, now.minusSeconds(3700), now));
        // 无 Expires 参数的短效直链维持保守 4 分钟窗口
        assertTrue(ExternalService.isResolvedFresh(unsigned, now.minusSeconds(180), now));
        assertFalse(ExternalService.isResolvedFresh(unsigned, now.minusSeconds(300), now));
    }
}
