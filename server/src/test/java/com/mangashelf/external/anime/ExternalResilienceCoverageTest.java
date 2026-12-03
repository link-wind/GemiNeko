package com.mangashelf.external.anime;

import com.mangashelf.catalog.CatalogService;
import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.HotspotCache;
import com.mangashelf.config.ProviderResilienceGuard;
import com.mangashelf.config.ProviderUnavailableException;
import com.mangashelf.external.provider.CatalogScoreRecomputer;
import com.mangashelf.external.provider.RuleEngine;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.ingestion.Job;
import com.mangashelf.ingestion.JobContext;
import com.mangashelf.ingestion.TransientJobException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证 external.anime 层目录同步熔断隔离与 503 透传。 */
class ExternalResilienceCoverageTest {

    private static ProviderResilienceGuard newGuard(int failureThreshold) {
        return new ProviderResilienceGuard(
                new StaticListableBeanFactory().getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class),
                true, 4, failureThreshold, 30, 500);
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

            TransientJobException ex = assertTimeout(Duration.ofMillis(900),
                    () -> assertThrows(TransientJobException.class, () -> handler.run(ctx)));
            assertEquals("UPSTREAM_CIRCUIT_OPEN", ex.errorCode());
            assertEquals(ProviderResilienceGuard.CircuitState.OPEN, guard.circuitState("sync:catalog:127.0.0.1"));
            assertEquals(2, hits.get());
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

        var catalog = mock(CatalogService.class);
        var service = new ExternalService(externals, catalog, ruleEngine, null, null, null, null, guard);
        var user = new CurrentUser(UUID.randomUUID(), "u", "USER");
        ProviderUnavailableException ex = assertThrows(ProviderUnavailableException.class,
                () -> service.parseEpisodes(user, UUID.randomUUID(), sourceId, "http://127.0.0.1:9999/ep"));
        assertEquals(503, ex.getStatus());
        assertEquals("CIRCUIT_OPEN", ex.getReason());
    }

    @Test
    void catalogSyncHandlerInvokesScoreRecomputerAfterSuccessfulSync() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            try (ex) {
                byte[] body = "{\"code\":1,\"pagecount\":1,\"list\":[]}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
            }
        });
        server.start();
        try (var httpClients = new ExternalHttpClients()) {
            UUID sourceId = UUID.randomUUID();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var externals = mock(ExternalRepository.class);
            when(externals.findSource(sourceId)).thenReturn(Optional.of(
                    new ExternalSource(sourceId, "test-vod", base, "{}", true, "", Instant.now(), Instant.now())));
            var recomputer = mock(CatalogScoreRecomputer.class);
            var handler = new CatalogSyncHandler(externals, mock(CatalogItemWriter.class), new ObjectMapper(),
                    mock(HotspotCache.class), recomputer,
                    httpClients.client(Duration.ofSeconds(5), HttpClient.Redirect.NEVER), null);

            var job = mock(Job.class);
            when(job.id()).thenReturn(UUID.randomUUID());
            when(job.syncSourceId()).thenReturn(sourceId);
            when(job.params()).thenReturn("{\"mode\":\"incremental\",\"hours\":24}");
            var ctx = new JobContext(job, 1, UUID.randomUUID(), null, (stage, msg) -> {}, () -> false);

            var result = handler.run(ctx);
            assertEquals(Job.STATUS_SUCCEEDED, result.status());
            assertEquals("synced:0", result.stage());
            verify(recomputer, times(1)).recomputeAnimeScores();
            verify(recomputer, never()).recomputeMangaScores();
        } finally {
            server.stop(0);
        }
    }
}
