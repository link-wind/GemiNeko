package com.mangashelf.external;

import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.HotspotCache;
import com.mangashelf.config.ProviderResilienceGuard;
import com.mangashelf.config.ProviderUnavailableException;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.ingestion.Job;
import com.mangashelf.ingestion.JobContext;
import com.mangashelf.ingestion.TransientJobException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 验证番剧/封面/目录同步外部源的韧性网关覆盖与状态码隔离（Wave 4-A）：
 * 1) RuleEngine：404 不误熔断，连续 503 打开 rule:<host> 断路器并快速失败；
 * 2) CoverCacheService：404 不误熔断，连续 503 打开 cover 断路器并短路后续回源；
 * 3) CatalogSyncHandler：连续 503 打开 sync:catalog:<host> 断路器并立即抛出 UPSTREAM_CIRCUIT_OPEN。
 */
class ExternalResilienceCoverageTest {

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

            // 404 不触发 cover:127.0.0.1 断路器
            for (int i = 0; i < 3; i++) {
                assertNull(coverCache.downloadPublicImage(url));
            }
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("cover:127.0.0.1"));

            // 连续 2 次 503 打开 cover:127.0.0.1 断路器，且不连坐其他图床域名
            status.set(503);
            assertNull(coverCache.downloadPublicImage(url));
            assertNull(coverCache.downloadPublicImage(url));
            assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("cover:127.0.0.1"));
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("cover:lain.bgm.tv"));

            // 熔断期内直接短路返回 null，不触达上游，且 getOrFetch 遇到熔断不写 60s 负缓存
            int hitsWhenOpen = hits.get();
            assertNull(coverCache.downloadPublicImage(url));
            assertEquals(hitsWhenOpen, hits.get());

            var fetcherCalls = new AtomicInteger();
            assertNull(coverCache.getOrFetch("catalog", "cb-item", () -> {
                fetcherCalls.incrementAndGet();
                throw new ProviderUnavailableException("cover:127.0.0.1", "CIRCUIT_OPEN", "open");
            }));
            // 未写入负缓存，恢复后立刻允许重试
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
    void catalogSyncHandlerOpensPerHostSyncCircuitAndFailsFast() throws Exception {
        var hits = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            try (ex) {
                hits.incrementAndGet();
                ex.sendResponseHeaders(503, -1);
            }
        });
        server.start();
        try (var httpClients = new ExternalHttpClients()) {
            var guard = newGuard(2);
            UUID sourceId = UUID.randomUUID();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var externals = mock(ExternalRepository.class);
            when(externals.findSource(sourceId)).thenReturn(Optional.of(
                    new ExternalSource(sourceId, "test-vod", base, "{}", true, "", Instant.now(), Instant.now())));
            var handler = new CatalogSyncHandler(externals, mock(CatalogItemWriter.class), new ObjectMapper(),
                    mock(HotspotCache.class), null,
                    httpClients.client(Duration.ofSeconds(5), HttpClient.Redirect.NEVER), guard);

            var job = mock(Job.class);
            when(job.id()).thenReturn(UUID.randomUUID());
            when(job.syncSourceId()).thenReturn(sourceId);
            when(job.params()).thenReturn("{\"mode\":\"incremental\",\"hours\":24}");
            var ctx = mock(JobContext.class);
            when(ctx.job()).thenReturn(job);

            // attempt 1 失败休眠 400ms；attempt 2 触发 sync:catalog:127.0.0.1 熔断后立刻抛出，不再休眠 1000ms
            TransientJobException ex = assertTimeout(Duration.ofMillis(900),
                    () -> assertThrows(TransientJobException.class, () -> handler.run(ctx)));
            assertEquals("UPSTREAM_CIRCUIT_OPEN", ex.errorCode());
            assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("sync:catalog:127.0.0.1"));
            assertEquals(2, hits.get());
            // 在线规则搜索同主机名仍保持独立 CLOSED
            assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("rule:127.0.0.1"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void externalServiceParseEpisodesPropagates503ProviderUnavailable() {
        var guard = newGuard(1);
        UUID sourceId = UUID.randomUUID();
        var externals = mock(ExternalRepository.class);
        when(externals.findSource(sourceId)).thenReturn(Optional.of(
                new ExternalSource(sourceId, "demo", "http://127.0.0.1:9999",
                        "{\"episodeListSelector\":\".ep\"}", true, "", Instant.now(), Instant.now())));
        var ruleEngine = mock(RuleEngine.class);
        try {
            when(ruleEngine.parseEpisodes(anyString(), anyString(), anyString()))
                    .thenThrow(new ProviderUnavailableException("rule:127.0.0.1", "CIRCUIT_OPEN", "open"));
        } catch (Exception ignored) {}

        var catalog = mock(com.mangashelf.catalog.CatalogService.class);
        var service = new ExternalService(externals, catalog, ruleEngine, null, null, null, null, guard);
        var user = new CurrentUser(UUID.randomUUID(), "u", "USER");
        ProviderUnavailableException ex = assertThrows(ProviderUnavailableException.class,
                () -> service.parseEpisodes(user, UUID.randomUUID(), sourceId, "http://127.0.0.1:9999/ep"));
        assertEquals(503, ex.getStatus());
        assertEquals("CIRCUIT_OPEN", ex.getReason());
    }

    @Test
    @SuppressWarnings("unchecked")
    void catalogRankingEnrichAbortsFastWithoutStampingEnrichedAtWhenCircuitsOpen() throws Exception {
        var guard = newGuard(1);
        // 预先将 sync:bangumi 与 sync:anilist 两个后台同步断路器打成 OPEN
        assertThrows(java.io.IOException.class, () -> guard.execute("sync:bangumi", "init", () -> {
            throw new java.io.IOException("down");
        }));
        assertThrows(java.io.IOException.class, () -> guard.execute("sync:anilist", "init", () -> {
            throw new java.io.IOException("down");
        }));

        var jdbc = mock(JdbcTemplate.class);
        // refreshBangumiSubjectVotes 查询返回空，主候选查询返回 5 条未补齐条目
        when(jdbc.query(contains("FROM bangumi_subjects"), any(RowMapper.class), any()))
                .thenReturn(List.of());
        when(jdbc.query(contains("FROM external_catalog_items"), any(RowMapper.class), any()))
                .thenAnswer(inv -> {
                    RowMapper<?> mapper = inv.getArgument(1);
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getObject("id", UUID.class)).thenReturn(UUID.randomUUID());
                    when(rs.getString("name")).thenReturn("测试番剧标题");
                    when(rs.getString("region")).thenReturn("UNKNOWN");
                    when(rs.getInt("region_confidence")).thenReturn(0);
                    when(rs.getObject("bangumi_subject_id", Long.class)).thenReturn(null);
                    return List.of(
                            mapper.mapRow(rs, 0), mapper.mapRow(rs, 1), mapper.mapRow(rs, 2),
                            mapper.mapRow(rs, 3), mapper.mapRow(rs, 4));
                });

        try (var httpClients = new ExternalHttpClients()) {
            var ranking = new CatalogRankingService(jdbc, new ObjectMapper(), mock(HotspotCache.class),
                    null, null,
                    httpClients.client(Duration.ofSeconds(5), HttpClient.Redirect.NORMAL), guard);

            // 5 条候选：首条确认双断路器均 OPEN 后即刻中止（不休眠 5×220ms，且绝不向任何条目写入 enriched_at = now()）
            var stats = assertTimeout(Duration.ofMillis(400), () -> ranking.enrichAnimeRatingsAndRegions(5));
            assertEquals(1, stats.checked());
            verify(jdbc, never()).update(contains("enriched_at"), any(Object[].class));
        }
    }
}
