package com.mangashelf.external.manga;

import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.ProviderResilienceGuard;
import com.mangashelf.config.ProviderUnavailableException;
import com.mangashelf.external.provider.BilibiliReaderService;
import com.mangashelf.external.provider.CatalogScoreRecomputer;
import com.mangashelf.external.provider.MangaSectionsService;
import com.mangashelf.external.provider.MangaSource;
import com.mangashelf.external.provider.MangaSourceRegistry;
import com.mangashelf.ingestion.Job;
import com.mangashelf.ingestion.JobContext;
import com.mangashelf.ingestion.TransientJobException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证 external.manga 层同步熔断隔离与控制器 503 透传。 */
class MangaResilienceCoverageTest {

    private static ProviderResilienceGuard newGuard(int failureThreshold) {
        return new ProviderResilienceGuard(
                new StaticListableBeanFactory().getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class),
                true, 4, failureThreshold, 30, 500);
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

    @Test
    void mangaCatalogSyncInvokesScoreRecomputerAfterSuccessfulSync() throws Exception {
        var source = mock(MangaSource.class);
        when(source.id()).thenReturn("demo");
        when(source.capabilities()).thenReturn(EnumSet.of(MangaSource.Capability.RANK));
        when(source.rank(anyInt())).thenReturn(java.util.List.of());
        when(source.sections(anyInt())).thenReturn(java.util.List.of());
        when(source.genres()).thenReturn(java.util.List.of());

        var registry = mock(MangaSourceRegistry.class);
        when(registry.find("demo")).thenReturn(Optional.of(source));
        var recomputer = mock(CatalogScoreRecomputer.class);

        var handler = new MangaCatalogSyncHandler(registry, mock(MangaCatalogRepository.class), new ObjectMapper(),
                null, ms -> {}, recomputer, null, null, null);
        var job = mock(Job.class);
        when(job.id()).thenReturn(UUID.randomUUID());
        when(job.params()).thenReturn("{\"sourceId\":\"demo\"}");
        var ctx = new JobContext(job, 1, UUID.randomUUID(), null, (stage, msg) -> {}, () -> false);

        var result = handler.run(ctx);
        assertEquals(Job.STATUS_SUCCEEDED, result.status());
        assertEquals("synced:0", result.stage());
        verify(recomputer, times(1)).recomputeMangaScores();
        verify(recomputer, never()).recomputeAnimeScores();
    }
}
