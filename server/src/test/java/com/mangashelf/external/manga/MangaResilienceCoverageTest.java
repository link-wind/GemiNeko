package com.mangashelf.external.manga;

import com.mangashelf.config.ApiException;
import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.ProviderResilienceGuard;
import com.mangashelf.config.ProviderUnavailableException;
import com.mangashelf.ingestion.Job;
import com.mangashelf.ingestion.JobContext;
import com.mangashelf.ingestion.TransientJobException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 验证外部漫画客户端的韧性网关全覆盖与在线/后台同步隔离（Wave 4-A）：
 * 1) sync:bilibili 连续 503 触发熔断后，在线 bilibili 阅读接口不受牵连；
 * 2) CopyManga 详情/阅读对 404 不误熔断，对连续 503 熔断且快速失败不触达上游；
 * 3) MangaRuleEngine 与 TencentPlainDecoder 对 404 不误熔断，对连续 503 触发熔断。
 */
class MangaResilienceCoverageTest {

    private static ProviderResilienceGuard newGuard(int failureThreshold) {
        return new ProviderResilienceGuard(
                new StaticListableBeanFactory().getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class),
                true, 4, failureThreshold, 30, 500);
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

            // 后台同步 ClassPage 连续 2 次 503 -> sync:bilibili 熔断
            assertThrows(ApiException.class, () -> bili.classPage(-1, 2, 1, 30));
            assertThrows(ApiException.class, () -> bili.classPage(-1, 2, 1, 30));
            assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("sync:bilibili"));
            assertEquals(2, classPageHits.get());

            // 第 3 次后台同步直接快速失败，不再触达上游
            assertEquals("CIRCUIT_OPEN", assertThrows(ProviderUnavailableException.class,
                    () -> bili.classPage(-1, 2, 1, 30)).getReason());
            assertEquals(2, classPageHits.get());

            // 在线阅读 GetImageIndex 完全隔离，保持 CLOSED 并立即成功
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("bilibili"));
            assertTrue(bili.index("2").path("images").isArray());
            assertEquals(1, liveIndexHits.get());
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

            // 连续 404 不触发熔断
            for (int i = 0; i < 3; i++) {
                assertEquals(404, assertThrows(ApiException.class, () -> detail.detail("missing-item")).getStatus());
            }
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("copymanga"));

            // 连续 2 次 503（分别来自 detail 与 reader）共享 copymanga 在线源并触发熔断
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

            // 1. MangaRuleEngine：404 不熔断，连续 503 打开 manga-rule:127.0.0.1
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

            // 2. TencentPlainDecoder：404 不熔断，连续 503 打开 tencent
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

            // HTTP 404 与 403 均不误触发 bilibili 断路器
            for (int status : new int[]{404, 404, 403, 403}) {
                httpStatus.set(status);
                assertEquals("BILIBILI_HTTP_ERROR",
                        assertThrows(ApiException.class, () -> bili.index("2")).getCode());
            }
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("bilibili"));

            // HTTP 200 业务 code != 0（如不存在的章节/无权访问）同样不得误触发断路器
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
    void mangaCatalogSyncAbortsOnOpenCircuitWithoutLeakingToOnlineSource() throws Exception {
        var guard = newGuard(1);
        assertThrows(java.io.IOException.class, () -> guard.execute("sync:tencent", "init", () -> {
            throw new java.io.IOException("down");
        }));

        var onlineSource = mock(MangaSource.class);
        var registry = mock(MangaSourceRegistry.class);
        when(registry.find("tencent")).thenReturn(Optional.of(onlineSource));
        var catalog = mock(MangaCatalogRepository.class);

        try (var httpClients = new ExternalHttpClients()) {
            var handler = new MangaCatalogSyncHandler(registry, catalog, new ObjectMapper(),
                    null, ms -> {}, null,
                    httpClients.direct(Duration.ofSeconds(5), HttpClient.Redirect.NEVER, HttpClient.Version.HTTP_1_1),
                    httpClients.client(Duration.ofSeconds(5), HttpClient.Redirect.NORMAL),
                    guard);

            var job = mock(Job.class);
            when(job.id()).thenReturn(UUID.randomUUID());
            when(job.params()).thenReturn("{\"sourceId\":\"tencent\",\"maxPages\":1}");
            var ctx = new JobContext(job, 1, UUID.randomUUID(), null, (stage, msg) -> {}, () -> false);

            TransientJobException ex = assertThrows(TransientJobException.class, () -> handler.run(ctx));
            assertEquals("UPSTREAM_CIRCUIT_OPEN", ex.errorCode());
            // 严禁在 sync:tencent 熔断后继续回落到在线规则源 syncProgressive
            verifyNoInteractions(onlineSource);
        }
    }

    @Test
    void mangaSourceControllerPropagates503ProviderUnavailable() throws Exception {
        var source = mock(MangaSource.class);
        when(source.id()).thenReturn("copymanga");
        when(source.name()).thenReturn("拷贝漫画");
        when(source.capabilities()).thenReturn(EnumSet.allOf(MangaSource.Capability.class));
        when(source.rank(anyInt())).thenThrow(
                new ProviderUnavailableException("copymanga", "CIRCUIT_OPEN", "open"));
        when(source.search(any(), any(), anyInt())).thenThrow(
                new ProviderUnavailableException("copymanga", "CIRCUIT_OPEN", "open"));

        var registry = mock(MangaSourceRegistry.class);
        when(registry.find("copymanga")).thenReturn(Optional.of(source));
        var sections = mock(MangaSectionsService.class);
        when(sections.get(eq(source), anyInt())).thenThrow(
                new ProviderUnavailableException("copymanga", "CIRCUIT_OPEN", "open"));

        var controller = new MangaSourceController(registry, sections,
                mock(BilibiliReaderService.class), mock(MangaCatalogRepository.class));

        assertEquals(503, assertThrows(ProviderUnavailableException.class,
                () -> controller.rank("copymanga", 10)).getStatus());
        assertEquals(503, assertThrows(ProviderUnavailableException.class,
                () -> controller.sections("copymanga", 10)).getStatus());
        assertEquals(503, assertThrows(ProviderUnavailableException.class,
                () -> controller.search("copymanga", "q", "zh", 10)).getStatus());
    }
}
