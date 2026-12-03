package com.mangashelf.external.provider;

import com.mangashelf.config.ApiException;
import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.ProviderResilienceGuard;
import com.mangashelf.config.ProviderUnavailableException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 外部源底层 Provider 韧性网关覆盖与隔离验证（Wave 4-A / 4-B）：
 * 1) RuleEngine：404 不误熔断，连续 503 打开 rule:<host> 并快速失败；
 * 2) CoverCacheService：按图床 host 隔离（cover:<host>），404 不误熔断，熔断短路不写 60s 负缓存；
 * 3) BilibiliHttpClient：sync:bilibili 熔断不牵连在线 bilibili，4xx 与业务 code != 0 不误熔断；
 * 4) CopyManga 详情/阅读：404 不误熔断，连续 503 打开 copymanga 断路器；
 * 5) MangaRuleEngine 与 TencentPlainDecoder：404 不误熔断，连续 503 触发熔断。
 */
class ProviderResilienceCoverageTest {

    private static ProviderResilienceGuard newGuard(int failureThreshold) {
        return new ProviderResilienceGuard(
                new StaticListableBeanFactory().getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class),
                true, 4, failureThreshold, 30, 500);
    }

    @Test
    void ruleEngineIgnores404AndTripsCircuitOnConsecutive503() throws Exception {
        var status = new AtomicInteger(404);
        var hits = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/search", ex -> {
            try (ex) {
                hits.incrementAndGet();
                ex.sendResponseHeaders(status.get(), -1);
            }
        });
        server.start();
        try (var httpClients = new ExternalHttpClients()) {
            var guard = newGuard(2);
            var engine = new RuleEngine(
                    httpClients.client(Duration.ofSeconds(5), HttpClient.Redirect.NORMAL),
                    new ObjectMapper(), guard);
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String rules = """
                    {
                      "searchMode": "html",
                      "searchUrl": "%s/search?q={keyword}",
                      "searchList": ".item",
                      "searchName": "a",
                      "searchUrlSelector": "a"
                    }
                    """.formatted(base);

            for (int i = 0; i < 3; i++) {
                assertThrows(RuleEngine.RuleEngineException.class, () -> engine.search(rules, base, "test"));
            }
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("rule:127.0.0.1"));

            status.set(503);
            assertThrows(RuleEngine.RuleEngineException.class, () -> engine.search(rules, base, "test"));
            assertThrows(RuleEngine.RuleEngineException.class, () -> engine.search(rules, base, "test"));
            assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("rule:127.0.0.1"));

            int hitsWhenOpen = hits.get();
            assertEquals("CIRCUIT_OPEN", assertThrows(ProviderUnavailableException.class,
                    () -> engine.search(rules, base, "test")).getReason());
            assertEquals(hitsWhenOpen, hits.get(), "断路器打开后不应继续访问规则站");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void coverCacheIgnores404AndTripsCircuitOnConsecutive503(@TempDir Path tempDir) throws Exception {
        var status = new AtomicInteger(404);
        var hits = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/cover.jpg", ex -> {
            try (ex) {
                hits.incrementAndGet();
                ex.sendResponseHeaders(status.get(), -1);
            }
        });
        server.start();
        try (var httpClients = new ExternalHttpClients()) {
            var guard = newGuard(2);
            var coverCache = new CoverCacheService(tempDir, null,
                    httpClients.client(Duration.ofSeconds(5), HttpClient.Redirect.NORMAL), guard) {
                @Override
                boolean isAllowedUri(URI uri) {
                    return true;
                }
            };
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/cover.jpg";

            for (int i = 0; i < 3; i++) {
                assertNull(coverCache.downloadPublicImage(url));
            }
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("cover:127.0.0.1"));

            status.set(503);
            assertNull(coverCache.downloadPublicImage(url));
            assertNull(coverCache.downloadPublicImage(url));
            assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("cover:127.0.0.1"));
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("cover:lain.bgm.tv"));

            int hitsWhenOpen = hits.get();
            assertNull(coverCache.downloadPublicImage(url));
            assertEquals(hitsWhenOpen, hits.get());

            var fetcherCalls = new AtomicInteger();
            assertNull(coverCache.getOrFetch("catalog", "cb-item", () -> {
                fetcherCalls.incrementAndGet();
                throw new ProviderUnavailableException("cover:127.0.0.1", "CIRCUIT_OPEN", "open");
            }));
            byte[] png = new byte[]{1, 2, 3, 4};
            CoverCacheService.CoverData recovered = coverCache.getOrFetch("catalog", "cb-item", () -> {
                fetcherCalls.incrementAndGet();
                return new CoverCacheService.CoverData(png, "image/png");
            });
            assertNotNull(recovered);
            assertEquals(2, fetcherCalls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void bilibiliSyncCircuitOpenDoesNotImpactLiveReaderCalls() throws Exception {
        var classPageHits = new AtomicInteger();
        var liveIndexHits = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/finger", ex -> {
            try (ex) {
                byte[] body = "{\"code\":0,\"data\":{\"b_3\":\"anon-a\",\"b_4\":\"anon-b\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
            }
        });
        server.createContext("/twirp/comic.v1.Comic/ClassPage", ex -> {
            try (ex) {
                classPageHits.incrementAndGet();
                ex.sendResponseHeaders(503, -1);
            }
        });
        server.createContext("/twirp/comic.v1.Comic/GetImageIndex", ex -> {
            try (ex) {
                liveIndexHits.incrementAndGet();
                byte[] body = "{\"code\":0,\"data\":{\"images\":[]}}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
            }
        });
        server.start();
        try (var httpClients = new ExternalHttpClients()) {
            URI root = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var guard = newGuard(2);
            var bili = new BilibiliHttpClient(new ObjectMapper(),
                    httpClients.direct(Duration.ofSeconds(5), HttpClient.Redirect.NEVER, HttpClient.Version.HTTP_1_1),
                    root, root.resolve("/finger"), guard, false);

            assertThrows(ApiException.class, () -> bili.classPage(-1, 2, 1, 30));
            assertThrows(ApiException.class, () -> bili.classPage(-1, 2, 1, 30));
            assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("sync:bilibili"));
            assertEquals(2, classPageHits.get());

            assertEquals("CIRCUIT_OPEN", assertThrows(ProviderUnavailableException.class,
                    () -> bili.classPage(-1, 2, 1, 30)).getReason());
            assertEquals(2, classPageHits.get());

            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("bilibili"));
            assertTrue(bili.index("2").path("images").isArray());
            assertEquals(1, liveIndexHits.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void bilibili4xxAndBusinessErrorsDoNotTripCircuit() throws Exception {
        var httpStatus = new AtomicInteger(404);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/finger", ex -> {
            try (ex) {
                byte[] body = "{\"code\":0,\"data\":{\"b_3\":\"anon-a\",\"b_4\":\"anon-b\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
            }
        });
        server.createContext("/twirp/comic.v1.Comic/GetImageIndex", ex -> {
            try (ex) {
                int s = httpStatus.get();
                if (s == 200) {
                    byte[] body = "{\"code\":1}".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, body.length);
                    ex.getResponseBody().write(body);
                } else {
                    ex.sendResponseHeaders(s, -1);
                }
            }
        });
        server.start();
        try (var httpClients = new ExternalHttpClients()) {
            URI root = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var guard = newGuard(2);
            var bili = new BilibiliHttpClient(new ObjectMapper(),
                    httpClients.direct(Duration.ofSeconds(5), HttpClient.Redirect.NEVER, HttpClient.Version.HTTP_1_1),
                    root, root.resolve("/finger"), guard, false);

            for (int status : new int[]{404, 404, 403, 403}) {
                httpStatus.set(status);
                assertEquals("BILIBILI_HTTP_ERROR",
                        assertThrows(ApiException.class, () -> bili.index("2")).getCode());
            }
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("bilibili"));

            httpStatus.set(200);
            for (int i = 0; i < 4; i++) {
                assertEquals("BILIBILI_API_UNAVAILABLE",
                        assertThrows(ApiException.class, () -> bili.index("2")).getCode());
            }
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("bilibili"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void copyMangaDetailAndReaderIgnore404AndTripOnConsecutive503() throws Exception {
        var status = new AtomicInteger(404);
        var hits = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            try (ex) {
                hits.incrementAndGet();
                ex.sendResponseHeaders(status.get(), -1);
            }
        });
        server.start();
        try (var httpClients = new ExternalHttpClients()) {
            var guard = newGuard(2);
            var mapper = new ObjectMapper();
            URI api = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v3");
            HttpClient client = httpClients.direct(Duration.ofSeconds(5), HttpClient.Redirect.NEVER, HttpClient.Version.HTTP_1_1);
            var detail = new CopyMangaHttpDetailService(mapper, client, api, Clock.systemUTC(), guard);
            var reader = new CopyMangaHttpReaderService(mapper, client, api, Clock.systemUTC(), guard);

            for (int i = 0; i < 3; i++) {
                assertEquals(404, assertThrows(ApiException.class, () -> detail.detail("missing-item")).getStatus());
            }
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("copymanga"));

            status.set(503);
            assertEquals(502, assertThrows(ApiException.class, () -> detail.detail("broken-item")).getStatus());
            assertEquals(502, assertThrows(ApiException.class,
                    () -> reader.pages("broken-item~00000000-0000-0000-0000-000000000001")).getStatus());
            assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("copymanga"));

            int hitsWhenOpened = hits.get();
            ProviderUnavailableException fastFail = assertThrows(ProviderUnavailableException.class,
                    () -> reader.pages("broken-item~00000000-0000-0000-0000-000000000002"));
            assertEquals("CIRCUIT_OPEN", fastFail.getReason());
            assertEquals(hitsWhenOpened, hits.get(), "熔断期不得继续请求上游");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mangaRuleEngineAndTencentDecoderRespectResilienceGuard() throws Exception {
        var status = new AtomicInteger(404);
        var hits = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            try (ex) {
                hits.incrementAndGet();
                ex.sendResponseHeaders(status.get(), -1);
            }
        });
        server.start();
        try (var httpClients = new ExternalHttpClients()) {
            var guard = newGuard(2);
            var mapper = new ObjectMapper();
            HttpClient client = httpClients.client(Duration.ofSeconds(5), HttpClient.Redirect.NEVER);
            String base = "http://127.0.0.1:" + server.getAddress().getPort();

            var ruleEngine = new MangaRuleEngine(mapper, List.of(), client, guard);
            String rules = """
                    {
                      "rank": { "mode": "html", "url": "%s/rank", "list": ".item", "fields": { "id": "a@href", "title": "a" } }
                    }
                    """.formatted(base);
            for (int i = 0; i < 3; i++) {
                assertThrows(IllegalStateException.class, () -> ruleEngine.rank(rules, "demo", 5));
            }
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("manga-rule:127.0.0.1"));

            status.set(503);
            assertThrows(IllegalStateException.class, () -> ruleEngine.rank(rules, "demo", 5));
            assertThrows(IllegalStateException.class, () -> ruleEngine.rank(rules, "demo", 5));
            assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("manga-rule:127.0.0.1"));
            int hitsAfterRuleOpen = hits.get();
            assertThrows(ProviderUnavailableException.class, () -> ruleEngine.rank(rules, "demo", 5));
            assertEquals(hitsAfterRuleOpen, hits.get());

            status.set(404);
            var decoder = new TencentPlainDecoder(client, guard);
            var pagesRule = mapper.readTree("{\"url\":\"" + base + "/plain/{id}\"}");
            for (int i = 0; i < 3; i++) {
                assertThrows(IllegalStateException.class, () -> decoder.decode(pagesRule, Map.of("id", "1")));
            }
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("tencent"));

            status.set(503);
            assertThrows(IllegalStateException.class, () -> decoder.decode(pagesRule, Map.of("id", "1")));
            assertThrows(IllegalStateException.class, () -> decoder.decode(pagesRule, Map.of("id", "1")));
            assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("tencent"));
            int hitsAfterTencentOpen = hits.get();
            assertThrows(ProviderUnavailableException.class, () -> decoder.decode(pagesRule, Map.of("id", "1")));
            assertEquals(hitsAfterTencentOpen, hits.get());
        } finally {
            server.stop(0);
        }
    }
}
