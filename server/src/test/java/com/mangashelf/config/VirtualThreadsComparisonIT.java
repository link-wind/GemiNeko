package com.mangashelf.config;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class VirtualThreadsComparisonIT {

    private static final int CALLERS = 64;
    private static final int POOL_SIZE = 8;

    @Test
    void comparesTomcatThreadModelsAndProviderBulkhead() throws Exception {
        var upstream = new SlowUpstream();
        try (var postgres = new PostgreSQLContainer(
                     DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));
             var upstreamExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
            postgres.start();
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), CALLERS);
            server.setExecutor(upstreamExecutor);
            server.createContext("/slow", upstream::handle);
            server.start();
            try {
                URI upstreamUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/slow");
                GroupResult platform = runGroup("A platform", false, false, postgres, upstreamUri, upstream);
                GroupResult virtual = runGroup("B virtual", true, false, postgres, upstreamUri, upstream);
                GroupResult guarded = runGroup("C virtual + bulkhead", true, true, postgres, upstreamUri, upstream);

                assertEquals(16, platform.peakUpstream(), "平台线程组应受 Tomcat max-threads=16 限制");
                assertTrue(virtual.peakUpstream() > 16, "无并发配额的虚拟线程组应突破平台线程上限");
                assertEquals(8, guarded.peakUpstream(), "虚拟线程 + Bulkhead 组应严格钳制上游并发在 8 以内");
                assertEquals(64, guarded.fast().ok(), "受保护组本地 DB 读应 100% 成功");
            } finally {
                server.stop(0);
            }
        }
    }

    private GroupResult runGroup(String name, boolean virtual, boolean guarded, PostgreSQLContainer postgres,
                                 URI upstreamUri, SlowUpstream upstream) throws Exception {
        var app = new SpringApplication(ExperimentApp.class);
        app.setWebApplicationType(WebApplicationType.SERVLET);
        HikariDataSource pool;
        GroupResult result;
        try (var context = (ServletWebServerApplicationContext) app.run(
                     "--spring.config.name=virtual-threads-experiment",
                     "--spring.main.banner-mode=off",
                     "--server.address=127.0.0.1",
                     "--server.port=0",
                     "--server.tomcat.threads.max=16",
                     "--server.tomcat.threads.min-spare=16",
                     "--spring.threads.virtual.enabled=" + virtual,
                     "--spring.datasource.url=" + postgres.getJdbcUrl(),
                     "--spring.datasource.username=" + postgres.getUsername(),
                     "--spring.datasource.password=" + postgres.getPassword(),
                     "--spring.datasource.hikari.maximum-pool-size=" + POOL_SIZE,
                     "--spring.datasource.hikari.minimum-idle=" + POOL_SIZE,
                     "--mangashelf.resilience.enabled=" + guarded,
                     "--mangashelf.resilience.max-concurrency-per-provider=8",
                     "--mangashelf.resilience.acquire-timeout-ms=500",
                     "--experiment.upstream=" + upstreamUri);
             var callers = Executors.newFixedThreadPool(CALLERS);
             var client = newClient()) {
            pool = context.getBean(HikariDataSource.class);
            String base = "http://127.0.0.1:" + context.getWebServer().getPort();
            HttpRequest slow = request(URI.create(base + "/slow"));
            HttpRequest fast = request(URI.create(base + "/read"));
            // 三组采用统一的快请求注入触发条件（8 个慢请求进入上游即注入本地 DB 读），保证公平对比
            int ready = 8;
            // 每组先跑一轮相同构成的预热请求，完成连接和 Servlet 初始化。
            assertEquals(200, call(client, fast, virtual).status());
            var poolStats = pool.getHikariPoolMXBean();
            runWave(48, 16, ready, callers, client, slow, fast, virtual, upstream);
            assertEquals(0, upstream.active.get());
            upstream.peak.set(0);
            upstream.calls.set(0);

            var slowSamples = new ArrayList<Sample>();
            var fastSamples = new ArrayList<Sample>();
            var peakActive = new AtomicInteger();
            var peakPending = new AtomicInteger();
            Thread sampler = Thread.ofVirtual().start(() -> {
                try {
                    while (!Thread.currentThread().isInterrupted()) {
                        peakActive.accumulateAndGet(poolStats.getActiveConnections(), Math::max);
                        peakPending.accumulateAndGet(poolStats.getThreadsAwaitingConnection(), Math::max);
                        Thread.sleep(1);
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            long start = System.nanoTime();
            try {
                for (int slowCount : List.of(48, 48, 32)) {
                    Wave wave = runWave(slowCount, CALLERS - slowCount, ready, callers, client,
                            slow, fast, virtual, upstream);
                    slowSamples.addAll(wave.slow());
                    fastSamples.addAll(wave.fast());
                }
            } finally {
                sampler.interrupt();
                sampler.join();
            }
            double elapsedSeconds = (System.nanoTime() - start) / 1_000_000_000.0;
            result = new GroupResult(upstream.peak.get(), Latency.of(slowSamples), Latency.of(fastSamples));
            double okRps = result.slow().ok() / elapsedSeconds;
            double rejectPct = slowSamples.isEmpty() ? 0.0 : (result.slow().rejected() * 100.0 / slowSamples.size());
            System.out.printf(Locale.ROOT, """
                    === VirtualThreadsComparisonIT | %s ===
                    64 client callers | 128 slow + 64 DB reads | upstream stub=60 ms | Hikari max=8
                    Slow: ok_rps=%.2f req/s reject_rate=%.2f%% | %s
                    DB read: %s
                    Peak upstream concurrency=%d | Hikari sampled peak active=%d pending=%d
                    """, name, okRps, rejectPct, result.slow(),
                    result.fast(), result.peakUpstream(), peakActive.get(), peakPending.get());

            assertEquals(128, result.slow().ok() + result.slow().rejected(), "慢请求仅允许 200 或配额 503");
            if (guarded) {
                assertTrue(result.slow().ok() > 0);
            } else {
                assertEquals(128, result.slow().ok());
            }
            assertEquals(64, result.fast().ok());
            assertEquals(result.slow().ok(), upstream.calls.get());
            assertEquals(0, upstream.active.get());
            assertEquals(0, poolStats.getActiveConnections());
            assertEquals(0, poolStats.getThreadsAwaitingConnection());
            assertTrue(peakActive.get() <= POOL_SIZE);
        }
        assertTrue(pool.isClosed(), "Tomcat 上下文关闭时应关闭连接池");
        return result;
    }

    private Wave runWave(int slowCount, int fastCount, int ready, ExecutorService callers,
                         HttpClient client, HttpRequest slow, HttpRequest fast, boolean virtual,
                         SlowUpstream upstream) throws Exception {
        var readySignal = new CountDownLatch(1);
        upstream.readiness = new Readiness(ready, readySignal);
        List<Future<Sample>> pendingSlow = submit(slowCount, callers, client, slow, virtual);
        assertTrue(readySignal.await(5, TimeUnit.SECONDS), "慢请求未达到预期并发");
        List<Future<Sample>> pendingFast = submit(fastCount, callers, client, fast, virtual);
        return new Wave(collect(pendingSlow), collect(pendingFast));
    }

    private List<Future<Sample>> submit(int count, ExecutorService callers,
                                        HttpClient client, HttpRequest request, boolean virtual) {
        var futures = new ArrayList<Future<Sample>>();
        for (int i = 0; i < count; i++) {
            futures.add(callers.submit(() -> call(client, request, virtual)));
        }
        return futures;
    }

    private List<Sample> collect(List<Future<Sample>> futures) throws Exception {
        var samples = new ArrayList<Sample>();
        for (var future : futures) samples.add(future.get(6, TimeUnit.SECONDS));
        return samples;
    }

    private static Sample call(HttpClient client, HttpRequest request, boolean virtual) throws Exception {
        long start = System.nanoTime();
        var response = client.send(request, HttpResponse.BodyHandlers.discarding());
        double elapsedMs = (System.nanoTime() - start) / 1_000_000.0;
        assertEquals(Boolean.toString(virtual), response.headers().firstValue("X-Thread-Virtual").orElse(null));
        return new Sample(response.statusCode(), elapsedMs);
    }

    private static HttpRequest request(URI uri) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build();
    }

    private static HttpClient newClient() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private record Sample(int status, double milliseconds) {}
    private record Wave(List<Sample> slow, List<Sample> fast) {}
    private record GroupResult(int peakUpstream, Latency slow, Latency fast) {}

    private record Latency(long ok, long rejected, double okP50, double okP95, double okMax) {
        static Latency of(List<Sample> samples) {
            var okTimes = samples.stream().filter(s -> s.status() == 200)
                    .map(Sample::milliseconds).sorted().toList();
            long okCount = okTimes.size();
            long rejectedCount = samples.stream().filter(sample -> sample.status() == 503).count();
            if (okTimes.isEmpty()) {
                return new Latency(0, rejectedCount, 0.0, 0.0, 0.0);
            }
            return new Latency(okCount, rejectedCount,
                    okTimes.get((okTimes.size() - 1) / 2),
                    okTimes.get((int) Math.ceil(okTimes.size() * 0.95) - 1),
                    okTimes.getLast());
        }

        @Override
        public String toString() {
            return String.format(Locale.ROOT, "ok=%d rejected(503)=%d | ok_p50=%.2f ok_p95=%.2f ok_max=%.2f ms",
                    ok, rejected, okP50, okP95, okMax);
        }
    }

    private static class SlowUpstream {
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger peak = new AtomicInteger();
        private final AtomicInteger calls = new AtomicInteger();
        private volatile Readiness readiness;

        void handle(HttpExchange exchange) throws IOException {
            int concurrent = active.incrementAndGet();
            peak.accumulateAndGet(concurrent, Math::max);
            calls.incrementAndGet();
            Readiness wave = readiness;
            if (concurrent >= wave.concurrency()) wave.signal().countDown();
            try (exchange) {
                try {
                    Thread.sleep(60);
                } finally {
                    active.decrementAndGet();
                }
                exchange.sendResponseHeaders(200, -1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("慢上游桩被中断", e);
            }
        }
    }

    private record Readiness(int concurrency, CountDownLatch signal) {}

    @TestConfiguration(proxyBeanMethods = false)
    @ImportAutoConfiguration({TomcatServletWebServerAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, DataSourceAutoConfiguration.class, JdbcTemplateAutoConfiguration.class})
    @Import({ProviderResilienceGuard.class, ExperimentController.class})
    static class ExperimentApp {}

    @TestComponent
    @RestController
    static class ExperimentController implements AutoCloseable {

        private final JdbcTemplate jdbc;
        private final ProviderResilienceGuard guard;
        private final HttpRequest upstreamRequest;
        private final HttpClient upstream = newClient();

        ExperimentController(JdbcTemplate jdbc, ProviderResilienceGuard guard,
                             @Value("${experiment.upstream}") URI upstreamUri) {
            this.jdbc = jdbc;
            this.guard = guard;
            this.upstreamRequest = request(upstreamUri);
        }

        @GetMapping("/slow")
        ResponseEntity<Void> slow() throws Exception {
            try {
                int status = guard.execute("experiment", "read", () ->
                        upstream.send(upstreamRequest, HttpResponse.BodyHandlers.discarding()).statusCode());
                return response(status);
            } catch (ProviderUnavailableException e) {
                return response(e.getStatus());
            }
        }

        @GetMapping("/read")
        ResponseEntity<Void> read() {
            return response(Integer.valueOf(1).equals(jdbc.queryForObject("SELECT 1", Integer.class)) ? 200 : 500);
        }

        private ResponseEntity<Void> response(int status) {
            return ResponseEntity.status(status)
                    .header("X-Thread-Virtual", Boolean.toString(Thread.currentThread().isVirtual())).build();
        }

        @Override
        public void close() {
            upstream.close();
        }
    }
}
