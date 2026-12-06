package com.mangashelf.config;

import com.mangashelf.ingestion.DomainEventInboxService;
import com.mangashelf.ingestion.DomainEventMessage;
import com.mangashelf.ingestion.JobMetrics;
import com.mangashelf.ingestion.OutboxRepository;
import com.mangashelf.library.NotificationEventConsumer;
import com.mangashelf.library.NotificationService;
import com.mangashelf.retrieval.SearchMetrics;
import com.mangashelf.storage.PresignService;
import com.rabbitmq.client.Channel;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.micrometer.metrics.autoconfigure.MetricsProperties;
import org.springframework.boot.micrometer.metrics.autoconfigure.PropertiesMeterFilter;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.ServerHttpObservationFilter;
import org.yaml.snakeyaml.Yaml;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ObservabilityContractTest {

    private static final Duration ELAPSED = Duration.ofMillis(50);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern ALL_QUERY_METRICS = Pattern.compile(
            "\\b((?:mangashelf|http_server|hikaricp)_[a-zA-Z0-9_]+)\\b");
    private static final Pattern SAMPLE_LINE = Pattern.compile(
            "(?m)^([a-zA-Z_:][a-zA-Z0-9_:]*)(?:\\{([^}]*)\\})?\\s+");
    private static final Pattern LABEL_KEY = Pattern.compile("([a-zA-Z_][a-zA-Z0-9_]*)=");
    private static final Pattern SELECTOR_LABELS = Pattern.compile(
            "\\b((?:mangashelf|http_server|hikaricp)_[a-zA-Z0-9_]+)\\{([^}]*)\\}");
    private static final Pattern AGG_CLAUSE = Pattern.compile(
            "\\b(?:sum|avg|min|max|count)\\s+by\\s*\\(([^)]+)\\)\\s*\\(");
    private static final Pattern VECTOR_MATCH_ON = Pattern.compile(
            "\\bon\\s*\\(([^)]+)\\)\\s*\\(");
    private static final Set<String> SCRAPE_META_LABELS = Set.of("instance", "job");

    @RestController
    static class ProbeController {
        @GetMapping("/api/v1/probe")
        String probe() {
            return "ok";
        }
    }

    @Test
    void activeGaugeTracksClientCreationReuseAndClose() {
        var registry = new SimpleMeterRegistry();
        try (var clients = new ExternalHttpClients(registry)) {
            var gauge = registry.get("mangashelf.http.clients.active").gauge();
            assertEquals(0, gauge.value());

            var first = clients.client(ELAPSED, HttpClient.Redirect.NEVER);
            assertEquals(1, gauge.value());
            assertSame(first, clients.client(ELAPSED, HttpClient.Redirect.NEVER));
            assertEquals(1, gauge.value());

            clients.client(ELAPSED, HttpClient.Redirect.NORMAL);
            assertEquals(2, gauge.value());
            clients.close();
            assertEquals(0, gauge.value());
        } finally {
            registry.close();
        }
    }

    @Test
    void outboxGaugeScrapeNeverQueriesDatabaseDirectly() {
        var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        var dbCalls = new AtomicInteger(0);
        var outbox = mock(OutboxRepository.class);
        when(outbox.countPending()).thenAnswer(inv -> {
            dbCalls.incrementAndGet();
            return 7L;
        });
        when(outbox.oldestPendingAgeSeconds()).thenAnswer(inv -> {
            dbCalls.incrementAndGet();
            return 42.5;
        });
        try {
            var metrics = new JobMetrics(registry, outbox);
            long startNs = System.nanoTime();
            String initialScrape = registry.scrape();
            long elapsedMs = Duration.ofNanos(System.nanoTime() - startNs).toMillis();

            assertEquals(0, dbCalls.get(), "Prometheus scrape() 绝不能同步查询 OutboxRepository");
            assertTrue(elapsedMs < 500, "scrape() 应瞬时返回，实测 " + elapsedMs + "ms");
            assertTrue(initialScrape.contains("mangashelf_outbox_pending 0.0"));

            metrics.refreshOutboxSnapshot();
            assertEquals(2, dbCalls.get());
            String refreshedScrape = registry.scrape();
            assertEquals(2, dbCalls.get(), "刷新后再次 scrape() 仍不得查库");
            assertTrue(refreshedScrape.contains("mangashelf_outbox_pending 7.0"));
            assertTrue(refreshedScrape.contains("mangashelf_outbox_oldest_pending_seconds 42.5"));

            // 模拟连接池耗尽导致后台刷新抛错：保留上次快照且不抛出异常
            when(outbox.countPending()).thenThrow(new IllegalStateException("HikariPool timeout"));
            assertDoesNotThrow(metrics::refreshOutboxSnapshot);
            String afterFailure = registry.scrape();
            assertTrue(afterFailure.contains("mangashelf_outbox_pending 7.0"));
        } finally {
            registry.close();
        }
    }

    @Test
    void dashboardAndAlertsReferenceRealPrometheusSamplesLabelsAndBuckets() throws Exception {
        Path obs = observabilityDirectory();
        JsonNode dashboard = JSON.readTree(Files.readString(obs.resolve("grafana-dashboard.json")));
        JsonNode alerts = readYaml(obs.resolve("alerts.yml"));
        JsonNode datasource = readYaml(obs.resolve("provisioning/datasources/prometheus.yml"))
                .path("datasources").get(0);
        assertEquals("prometheus", datasource.path("uid").asString());
        assertEquals("prometheus", datasource.path("type").asString());

        Set<String> queries = new TreeSet<>();
        Set<Integer> panelIds = new TreeSet<>();
        JsonNode panels = dashboard.path("panels");
        assertEquals(12, panels.size());
        for (JsonNode panel : panels) {
            assertTrue(panel.path("id").isIntegralNumber());
            assertTrue(panelIds.add(panel.path("id").asInt()), "重复面板 ID：" + panel.path("id"));
            assertDatasource(datasource, panel.path("datasource"));
            assertFalse(panel.path("targets").isEmpty());
            for (JsonNode target : panel.path("targets")) {
                assertDatasource(datasource, target.path("datasource"));
                queries.add(target.path("expr").asString());
            }
        }
        int ruleCount = 0;
        for (JsonNode group : alerts.path("groups")) {
            for (JsonNode rule : group.path("rules")) {
                queries.add(rule.path("expr").asString());
                ruleCount++;
            }
        }
        assertEquals(6, ruleCount);

        var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        registry.config().meterFilter(new PropertiesMeterFilter(metricsProperties()));
        try (var clients = new ExternalHttpClients(registry)) {
            clients.client(ELAPSED, HttpClient.Redirect.NEVER);
            registerBusinessSamples(registry);
            registerFrameworkSamples(registry);

            String scrape = registry.scrape();
            Map<String, Set<String>> exportedLabelsByMetric = parseExportedSampleLabels(scrape);

            // 1. 全量指标名核对（含 mangashelf_*、http_server_*、hikaricp_*）
            Set<String> referenced = queries.stream()
                    .flatMap(query -> ALL_QUERY_METRICS.matcher(query).results())
                    .map(MatchResult::group)
                    .collect(Collectors.toCollection(TreeSet::new));
            assertFalse(referenced.isEmpty());
            Set<String> missing = new TreeSet<>(referenced);
            missing.removeAll(exportedLabelsByMetric.keySet());
            assertTrue(missing.isEmpty(), () -> "Prometheus 未导出的指标：" + missing);

            // 2. 选择器标签键核对（仅排除抓取元标签 instance/job；le 仅允许存在于 *_bucket 指标本身）
            for (String query : queries) {
                Matcher sel = SELECTOR_LABELS.matcher(query);
                while (sel.find()) {
                    String metric = sel.group(1);
                    String body = sel.group(2);
                    Set<String> actualLabels = exportedLabelsByMetric.getOrDefault(metric, Set.of());
                    Matcher keyMatcher = LABEL_KEY.matcher(body);
                    while (keyMatcher.find()) {
                        String label = keyMatcher.group(1);
                        if (SCRAPE_META_LABELS.contains(label)) continue;
                        assertTrue(actualLabels.contains(label),
                                () -> "指标 " + metric + " 缺少选择器标签 " + label + "，实际标签=" + actualLabels);
                    }
                }
                // 3. 按各自聚合/匹配子表达式输入指标逐项核对 by/on 标签（不全局豁免 le，也不跨不相关子句取并集）
                assertSubexpressionLabels(query, AGG_CLAUSE, exportedLabelsByMetric);
                assertSubexpressionLabels(query, VECTOR_MATCH_ON, exportedLabelsByMetric);
            }

            // 4. 核验 application.yml 配置的 5 组直方图首末有限桶边界（防 min/max 漏配）
            assertFiniteBucketBounds(scrape, "http_server_requests_seconds_bucket", 0.005, 30.0);
            assertFiniteBucketBounds(scrape, "mangashelf_provider_call_duration_seconds_bucket", 0.005, 30.0);
            assertFiniteBucketBounds(scrape, "mangashelf_search_duration_seconds_bucket", 0.005, 30.0);
            assertFiniteBucketBounds(scrape, "mangashelf_outbox_confirm_duration_seconds_bucket", 0.005, 30.0);
            assertFiniteBucketBounds(scrape, "mangashelf_jobs_duration_seconds_bucket", 0.005, 600.0);
        } finally {
            registry.close();
        }
    }

    private static void assertSubexpressionLabels(String query, Pattern clausePattern,
                                                  Map<String, Set<String>> exportedLabelsByMetric) {
        Matcher m = clausePattern.matcher(query);
        while (m.find()) {
            String rawLabels = m.group(1);
            int openParenIdx = m.end() - 1;
            String inner = extractBalancedParens(query, openParenIdx);
            List<String> innerMetrics = ALL_QUERY_METRICS.matcher(inner).results()
                    .map(MatchResult::group).distinct().toList();
            assertFalse(innerMetrics.isEmpty(), () -> "子表达式未匹配到任何指标：" + inner);
            for (String raw : rawLabels.split(",")) {
                String label = raw.trim();
                if (label.isEmpty() || SCRAPE_META_LABELS.contains(label)) continue;
                for (String metric : innerMetrics) {
                    Set<String> actualLabels = exportedLabelsByMetric.getOrDefault(metric, Set.of());
                    assertTrue(actualLabels.contains(label),
                            () -> "子表达式 [" + inner + "] 的指标 " + metric
                                    + " 缺少标签 " + label + "，实际标签=" + actualLabels);
                }
            }
        }
    }

    private static String extractBalancedParens(String text, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return text.substring(openIdx + 1, i);
                }
            }
        }
        return text.substring(openIdx + 1);
    }

    private static void registerFrameworkSamples(MeterRegistry registry) throws Exception {
        // 通过真实 Spring MVC ServerHttpObservationFilter + MockMvc 触发 HTTP 观测样本，真实核验 uri/status/le 标签
        ObservationRegistry observations = ObservationRegistry.create();
        observations.observationConfig().observationHandler(new DefaultMeterObservationHandler(registry));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .addFilters(new ServerHttpObservationFilter(observations))
                .build();
        mvc.perform(get("/api/v1/probe")).andExpect(status().isOk());

        // 通过真实 HikariCP MicrometerMetricsTrackerFactory 绑定连接池指标
        var factory = new MicrometerMetricsTrackerFactory(registry);
        var hikariConfig = new HikariConfig();
        hikariConfig.setPoolName("mangashelf-api");
        var poolStats = mock(com.zaxxer.hikari.metrics.PoolStats.class);
        var tracker = factory.create(hikariConfig.getPoolName(), poolStats);
        assertNotNull(tracker);
    }

    private static void registerBusinessSamples(MeterRegistry registry) throws Exception {
        var guard = new ProviderResilienceGuard(registry, true, 6, 4,
                Duration.ofSeconds(30), ELAPSED, Clock.systemUTC());
        guard.execute("live:test", "search", () -> "ok");

        var search = new SearchMetrics(registry);
        search.recordSearch("keyword", "literal", ELAPSED);
        search.recordEmbed("query", ELAPSED);

        var jobs = new JobMetrics(registry, mock(OutboxRepository.class));
        jobs.recordOutboxDispatch("ack");
        jobs.recordOutboxConfirm(ELAPSED);
        jobs.recordJobOutcome("process", "success", ELAPSED);
        jobs.recordLeaseRecovered();
        jobs.recordStaleLeaseRejected();
        jobs.recordDlqRouted();

        new SharedCacheHelper(mock(StringRedisTemplate.class), registry);
        registerCacheBroadcastSamples(registry);
        registerPresignSamples(registry);
        registerNotificationSamples(registry);
    }

    private static void registerCacheBroadcastSamples(MeterRegistry registry) {
        var broadcaster = new RabbitHotspotCacheBroadcaster(mock(RabbitTemplate.class), registry, 16);
        try {
            var cache = new HotspotCache(true, 16, registry, broadcaster);
            cache.getOrLoad("home", "test", Duration.ofMinutes(1), () -> "entry");
            cache.invalidate("test");
            await().pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(2)).until(() -> {
                var acks = registry.find("mangashelf.hotspot.cache.broadcast")
                        .tags("direction", "broker", "result", "ack").counter();
                return acks != null && acks.count() == 1.0;
            });
        } finally {
            broadcaster.shutdown();
        }
    }

    private static void registerPresignSamples(MeterRegistry registry) throws Exception {
        var storage = new MangaShelfProperties.Storage("http://localhost:9000", "us-east-1", "test",
                "test", "test", true, 600);
        var props = new MangaShelfProperties(UUID.randomUUID(), "test", "test", storage,
                null, null, null, null, null);
        var presigner = mock(S3Presigner.class);
        var response = mock(PresignedGetObjectRequest.class);
        when(response.url()).thenReturn(URI.create("http://localhost:9000/test/sample").toURL());
        when(presigner.presignGetObject(any(GetObjectPresignRequest.class)))
                .thenReturn(response);

        var beans = new StaticListableBeanFactory();
        beans.addBean("registry", registry);
        var service = new PresignService(presigner, props, true, beans.getBeanProvider(MeterRegistry.class));
        service.presignGet("sample");
        service.presignGet("sample");
    }

    private static void registerNotificationSamples(MeterRegistry registry) throws IOException {
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var inbox = mock(DomainEventInboxService.class);
        var consumer = new NotificationEventConsumer(inbox, mock(NotificationService.class),
                JSON, new TransactionTemplate(manager), registry);

        var event = new DomainEventMessage(UUID.randomUUID(), "catalog.work.published",
                DomainEventMessage.CURRENT_SCHEMA_VERSION, DomainEventMessage.AGGREGATE_WORK,
                UUID.randomUUID(), 1, Instant.now(), DomainEventMessage.ACTION_UPSERT);
        var properties = new MessageProperties();
        properties.setReceivedRoutingKey(event.eventType());
        consumer.onDomainEvent(new Message(JSON.writeValueAsBytes(event), properties), mock(Channel.class));
    }

    private static Map<String, Set<String>> parseExportedSampleLabels(String scrape) {
        Map<String, Set<String>> map = new HashMap<>();
        Matcher m = SAMPLE_LINE.matcher(scrape);
        while (m.find()) {
            String metric = m.group(1);
            Set<String> labels = map.computeIfAbsent(metric, k -> new HashSet<>());
            String rawLabels = m.group(2);
            if (rawLabels != null && !rawLabels.isEmpty()) {
                Matcher lm = LABEL_KEY.matcher(rawLabels);
                while (lm.find()) {
                    labels.add(lm.group(1));
                }
            }
        }
        return map;
    }

    private static void assertFiniteBucketBounds(String scrape, String bucketMetric,
                                                 double expectedMin, double expectedMax) {
        Pattern p = Pattern.compile("(?m)^" + Pattern.quote(bucketMetric) + "\\{[^}]*le=\"([^\"]+)\"[^}]*\\}");
        Matcher m = p.matcher(scrape);
        List<Double> finite = new ArrayList<>();
        while (m.find()) {
            String raw = m.group(1);
            if (!"+Inf".equals(raw)) {
                finite.add(Double.parseDouble(raw));
            }
        }
        assertFalse(finite.isEmpty(), "指标缺少有限直方图桶：" + bucketMetric);
        finite.sort(Double::compareTo);
        assertEquals(expectedMin, finite.getFirst(), 1e-6, bucketMetric + " 首个有限桶不匹配");
        assertEquals(expectedMax, finite.getLast(), 1e-6, bucketMetric + " 末个有限桶不匹配");
    }

    private static MetricsProperties metricsProperties() throws IOException {
        var environment = new StandardEnvironment();
        var sources = new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"));
        sources.forEach(environment.getPropertySources()::addFirst);
        return Binder.get(environment).bind("management.metrics", Bindable.of(MetricsProperties.class)).get();
    }

    private static JsonNode readYaml(Path path) throws IOException {
        try (var reader = Files.newBufferedReader(path)) {
            return JSON.valueToTree(new Yaml().load(reader));
        }
    }

    private static void assertDatasource(JsonNode expected, JsonNode actual) {
        assertEquals(expected.path("uid").asString(), actual.path("uid").asString());
        assertEquals(expected.path("type").asString(), actual.path("type").asString());
    }

    private static Path observabilityDirectory() {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path obs = dir.resolve("deploy/observability");
            if (Files.isDirectory(obs)) {
                return obs;
            }
        }
        throw new IllegalStateException("找不到 deploy/observability");
    }
}
