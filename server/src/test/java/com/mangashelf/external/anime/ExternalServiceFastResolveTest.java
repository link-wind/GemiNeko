package com.mangashelf.external.anime;

import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.ProviderResilienceGuard;
import com.mangashelf.external.provider.FastPlaybackResolver;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.ingestion.Job;
import com.mangashelf.ingestion.JobCreationService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExternalServiceFastResolveTest {

    @Test
    void sameEpisodeLockWaitReducesTheSecondCallersHttpBudget() throws Exception {
        var firstRequest = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var releaseSecond = new CountDownLatch(1);
        var httpRequests = new AtomicInteger();
        ExecutorService serverPool = Executors.newFixedThreadPool(4);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverPool);
        server.createContext("/episode", exchange -> {
            try (exchange) {
                if (httpRequests.incrementAndGet() == 1) {
                    firstRequest.countDown();
                    releaseFirst.await(10, TimeUnit.SECONDS);
                    exchange.sendResponseHeaders(404, -1);
                } else {
                    exchange.sendResponseHeaders(200, 100);
                    exchange.getResponseBody().write(65);
                    exchange.getResponseBody().flush();
                    releaseSecond.await(12, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try (var httpClients = new ExternalHttpClients();
             var callers = Executors.newFixedThreadPool(2)) {
            UUID episodeId = UUID.randomUUID();
            var episode = new ExternalEpisode(episodeId, null, UUID.randomUUID(), UUID.randomUUID(),
                    "第 1 集", "http://127.0.0.1:" + server.getAddress().getPort() + "/episode", 1, Instant.now(),
                    null, null, null, "", 0, "");
            var repository = mock(ExternalRepository.class);
            when(repository.findEpisode(episodeId)).thenReturn(Optional.of(episode));
            var jobs = mock(JobCreationService.class);
            var service = new ExternalService(repository, null, null, jobs, null, null,
                    new FastPlaybackResolver(httpClients), (ProviderResilienceGuard) null);
            var user = new CurrentUser(UUID.randomUUID(), "tester", "USER");

            var first = callers.submit(() -> service.resolvePlayback(user, episodeId));
            assertTrue(firstRequest.await(3, TimeUnit.SECONDS));
            var secondStarted = new CountDownLatch(1);
            long start = System.nanoTime();
            var second = callers.submit(() -> {
                secondStarted.countDown();
                return service.resolvePlayback(user, episodeId);
            });
            assertTrue(secondStarted.await(1, TimeUnit.SECONDS));
            Thread.sleep(3000);
            // HttpServer 拥有 4 线程并发执行器，此处仍为 1 严格证明分段锁阻塞了第二个调用方
            assertEquals(1, httpRequests.get());
            releaseFirst.countDown();
            assertNull(first.get(2, TimeUnit.SECONDS).playUrl());

            long remaining = TimeUnit.MILLISECONDS.toNanos(7500) - (System.nanoTime() - start);
            assertNull(second.get(remaining, TimeUnit.NANOSECONDS).playUrl());
            assertEquals(2, httpRequests.get());
            verify(jobs, times(2)).create(eq(Job.KIND_EXTERNAL_RESOLVE), eq(user.id()),
                    isNull(), isNull(), isNull(), isNull(), eq(episodeId), isNull(), isNull(), anyString());
        } finally {
            releaseFirst.countDown();
            releaseSecond.countDown();
            server.stop(0);
            serverPool.shutdownNow();
        }
    }

    @Test
    void saturatedProviderBulkheadFallsBackImmediatelyWithoutHittingUpstream() throws Exception {
        var httpRequests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/episode", exchange -> {
            try (exchange) {
                httpRequests.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();

        var guard = new ProviderResilienceGuard(
                new StaticListableBeanFactory().getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class),
                true, 1, 4, 30, 1500);
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/episode";
        String provider = FastPlaybackResolver.providerKey(url);
        var permitHeld = new CountDownLatch(1);
        var releasePermit = new CountDownLatch(1);

        try (var httpClients = new ExternalHttpClients();
             var pool = Executors.newSingleThreadExecutor()) {
            var holder = pool.submit(() -> {
                try {
                    guard.execute(provider, "hold", () -> {
                        permitHeld.countDown();
                        releasePermit.await(5, TimeUnit.SECONDS);
                        return "ok";
                    });
                } catch (Exception ignored) {}
            });
            assertTrue(permitHeld.await(2, TimeUnit.SECONDS));

            UUID episodeId = UUID.randomUUID();
            var episode = new ExternalEpisode(episodeId, null, UUID.randomUUID(), UUID.randomUUID(),
                    "第 1 集", url, 1, Instant.now(), null, null, null, "", 0, "");
            var repository = mock(ExternalRepository.class);
            when(repository.findEpisode(episodeId)).thenReturn(Optional.of(episode));
            var jobs = mock(JobCreationService.class);
            var service = new ExternalService(repository, null, null, jobs, null, null,
                    new FastPlaybackResolver(httpClients), guard);
            var user = new CurrentUser(UUID.randomUUID(), "tester", "USER");

            var status = assertTimeout(Duration.ofMillis(500), () -> service.resolvePlayback(user, episodeId));
            assertNull(status.playUrl());
            assertEquals(0, httpRequests.get(), "并发配额已满时应直接回落异步队列而不触达上游");
            verify(jobs).create(eq(Job.KIND_EXTERNAL_RESOLVE), eq(user.id()),
                    isNull(), isNull(), isNull(), isNull(), eq(episodeId), isNull(), isNull(), anyString());

            releasePermit.countDown();
            holder.get(2, TimeUnit.SECONDS);
        } finally {
            releasePermit.countDown();
            server.stop(0);
        }
    }

    @Test
    void appliesTieredFreshnessWindowForSignedVsUnsignedUrls() {
        Instant now = Instant.ofEpochSecond(1_700_000_000L);
        String signed = "https://cdn.example.com/a.mp4?Expires=1700007200&Signature=x";
        String unsigned = "https://cdn.example.com/a.m3u8?t=short";

        assertTrue(ExternalService.isResolvedFresh(signed, now.minusSeconds(1800), now));
        assertFalse(ExternalService.isResolvedFresh(signed, now.minusSeconds(3700), now));
        assertTrue(ExternalService.isResolvedFresh(unsigned, now.minusSeconds(180), now));
        assertFalse(ExternalService.isResolvedFresh(unsigned, now.minusSeconds(300), now));
    }
}
