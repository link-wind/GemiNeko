package com.mangashelf.ingestion;

import com.mangashelf.config.MangaShelfProperties;
import com.mangashelf.config.RabbitTopologyConfig;
import com.mangashelf.storage.Asset;
import com.mangashelf.storage.AssetRepository;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Import(WorkerMixedWorkloadIsolationIT.WorkloadConfiguration.class)
@DirtiesContext
@ActiveProfiles("worker")
// 测试显式触发派发，防止首次定时扫描在测试清理数据前抢跑。
@MockitoBean(types = TaskScheduler.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=true",
        "mangashelf.embedding.enabled=false",
        "mangashelf.bangumi.enabled=false",
        "mangashelf.redis.enabled=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "mangashelf.jobs.resolve-concurrency=2",
        "mangashelf.jobs.process-concurrency=1",
        "mangashelf.jobs.index-concurrency=1",
        "spring.rabbitmq.listener.simple.prefetch=1"
})
class WorkerMixedWorkloadIsolationIT {

    @Autowired private JobCreationService creation;
    @Autowired private JobDispatcher dispatcher;
    @Autowired private RabbitListenerEndpointRegistry listeners;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AssetRepository assets;
    @Autowired private Workload workload;

    @Test
    void resolveCompletesWhileProcessAndIndexQueuesAreBacklogged() throws Exception {
        UUID owner = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO users (id, login, password_hash, role, status)
                VALUES (?, 'mixed-workload', '{noop}test', 'USER', 'ACTIVE')
                """, owner);
        Targets targets = createTargets(owner);
        Map<String, Integer> quotas = Map.of(
                RabbitTopologyConfig.QUEUE_CONTENT_PROCESS, 1,
                RabbitTopologyConfig.QUEUE_CONTENT_INDEX, 1,
                RabbitTopologyConfig.QUEUE_CONTENT_RESOLVE, 2);
        var jobListeners = listeners.getListenerContainers().stream()
                .filter(SimpleMessageListenerContainer.class::isInstance)
                .map(SimpleMessageListenerContainer.class::cast)
                .filter(container -> quotas.containsKey(container.getQueueNames()[0]))
                .toList();
        assertEquals(3, jobListeners.size());
        try {
            for (var listener : jobListeners) {
                listener.start();
                assertEquals(quotas.get(listener.getQueueNames()[0]), listener.getActiveConsumerCount());
            }

            // 1. 空载基线：无批处理积压时 4 个交互式 resolve 的端到端完成延迟
            UUID baselineOwner = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO users (id, login, password_hash, role, status)
                    VALUES (?, 'mixed-baseline', '{noop}test', 'USER', 'ACTIVE')
                    """, baselineOwner);
            Targets baselineTargets = createTargets(baselineOwner);
            for (int i = 0; i < 4; i++) {
                submit(Job.KIND_EXTERNAL_RESOLVE, baselineOwner, null, null, baselineTargets.episode());
            }
            assertEquals(4, dispatcher.dispatchBatch(Duration.ofSeconds(30)));
            awaitCompletion(baselineOwner, 4);
            List<Double> idleResolve = completionTimes(baselineOwner, true);
            assertEquals(4, idleResolve.size());

            // 2. 混合负载：先制造 6 个 process + 3 个 index 慢任务积压，再投递 4 个交互式 resolve
            for (int i = 0; i < 6; i++) {
                submit(Job.KIND_VERIFY, owner, createUploadSession(owner), null, null);
            }
            for (int i = 0; i < 3; i++) {
                submit(Job.KIND_INDEX_BUILD, owner, null, targets.index(), null);
            }
            assertEquals(9, dispatcher.dispatchBatch(Duration.ofSeconds(30)));
            assertTrue(workload.processStarted.await(5, TimeUnit.SECONDS), "process 消费者未开始工作");
            assertTrue(workload.indexStarted.await(5, TimeUnit.SECONDS), "index 消费者未开始工作");

            for (int i = 0; i < 4; i++) {
                submit(Job.KIND_EXTERNAL_RESOLVE, owner, null, null, targets.episode());
            }
            assertEquals(4, dispatcher.dispatchBatch(Duration.ofSeconds(30)));

            awaitCompletion(owner, 13);
            List<Double> interactive = completionTimes(owner, true);
            List<Double> batch = completionTimes(owner, false);
            assertEquals(4, interactive.size());
            assertEquals(9, batch.size());
            double processLead = completionLead(owner, Job.KIND_VERIFY);
            double indexLead = completionLead(owner, Job.KIND_INDEX_BUILD);
            System.out.printf(java.util.Locale.ROOT, """
                    === WorkerMixedWorkloadIsolationIT ===
                    PostgreSQL 18 + RabbitMQ 4 | resolve/process/index=2/1/1 | prefetch=1
                    范围：验证 RabbitMQ 三队列消费者隔离（6 个 process + 3 个 index 各 500 ms；4 个 resolve 各 40 ms）
                    从任务创建到数据库记录成功的延迟（ms，nearest rank）
                    %s
                    %s
                    %s
                    最后一个 resolve 比 process、index 队列清空分别早 %.2f ms、%.2f ms
                    """, summary("idle resolve (baseline)", idleResolve),
                    summary("mixed resolve", interactive), summary("process + index", batch),
                    processLead, indexLead);
            // 结构性隔离断言（避免 CI 调度抖动导致脆性失败）
            assertTrue(batch.getLast() > 1800, "批处理队列未形成预期积压");
            assertTrue(interactive.getLast() < batch.getLast(), "交互任务应远早于批处理尾延迟完成");
            assertTrue(processLead > 1000 && indexLead > 0, "交互任务应在两条批处理队列清空前完成");
        } finally {
            jobListeners.forEach(SimpleMessageListenerContainer::stop);
        }
    }

    private void awaitCompletion(UUID owner, int expectedCount) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            List<String> states = jdbc.queryForList("SELECT status FROM jobs WHERE owner_id = ?", String.class, owner);
            assertFalse(states.contains(Job.STATUS_FAILED), "实验任务执行失败");
            if (states.size() == expectedCount && states.stream().allMatch(Job.STATUS_SUCCEEDED::equals)) return;
            Thread.sleep(10);
        }
        fail(expectedCount + " 个实验任务未在时限内写入成功状态");
    }

    private List<Double> completionTimes(UUID owner, boolean interactive) {
        return jdbc.queryForList("""
                SELECT EXTRACT(EPOCH FROM (updated_at - created_at)) * 1000 AS elapsed
                FROM jobs WHERE owner_id = ? AND (kind = 'external.resolve') = ?
                ORDER BY elapsed
                """, Double.class, owner, interactive);
    }

    private double completionLead(UUID owner, String batchKind) {
        return jdbc.queryForObject("""
                SELECT EXTRACT(EPOCH FROM (
                    MAX(updated_at) FILTER (WHERE kind = ?)
                    - MAX(updated_at) FILTER (WHERE kind = 'external.resolve')
                )) * 1000 FROM jobs WHERE owner_id = ?
                """, Double.class, batchKind, owner);
    }

    private static String summary(String label, List<Double> times) {
        return String.format(java.util.Locale.ROOT, "%s n=%d min=%.2f p50=%.2f p95=%.2f max=%.2f",
                label, times.size(), times.getFirst(), times.get((times.size() - 1) / 2),
                times.get((int) Math.ceil(times.size() * 0.95) - 1), times.getLast());
    }

    private void submit(String kind, UUID owner, UUID session, UUID index, UUID episode) {
        creation.create(kind, owner, session, null, null, index, episode, null, null,
                "mixed-workload-" + UUID.randomUUID());
    }

    private UUID createUploadSession(UUID owner) {
        UUID session = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO upload_sessions (id, owner_id, purpose, object_key, status,
                                             idempotency_key, request_hash, expires_at)
                VALUES (?, ?, 'MANGA_PAGE', ?, 'PENDING', ?, 'hash', now() + interval '10 minutes')
                """, session, owner, "mixed-workload/" + session, session.toString());
        return session;
    }

    private Targets createTargets(UUID owner) {
        UUID work = UUID.randomUUID();
        UUID chapter = UUID.randomUUID();
        UUID revision = UUID.randomUUID();
        UUID index = UUID.randomUUID();
        UUID source = UUID.randomUUID();
        UUID episode = UUID.randomUUID();
        UUID asset = assets.insertVerified(owner, "mixed-workload/" + revision, Asset.KIND_ORIGINAL,
                "image/png", 1024L, "0".repeat(64), null);
        jdbc.update("INSERT INTO works (id, owner_id, title) VALUES (?, ?, '混合负载样本')", work, owner);
        jdbc.update("INSERT INTO chapters (id, work_id, ordinal) VALUES (?, ?, 1)", chapter, work);
        jdbc.update("""
                INSERT INTO chapter_revisions (id, chapter_id, revision_no, source_asset_id) VALUES (?, ?, 1, ?)
                """, revision, chapter, asset);
        jdbc.update("""
                INSERT INTO index_generations (id, chapter_revision_id, pipeline_version, source_manifest_sha256)
                VALUES (?, ?, 'test', ?)
                """, index, revision, "0".repeat(64));
        jdbc.update("""
                INSERT INTO external_sources (id, name, base_url, rules)
                VALUES (?, ?, 'https://example.test', '{}'::jsonb)
                """, source, source.toString());
        jdbc.update("""
                INSERT INTO external_episodes (id, work_id, source_id, title, episode_url, ordinal)
                VALUES (?, ?, ?, '样本', 'https://example.test/episode', 1)
                """, episode, work, source);
        return new Targets(index, episode);
    }

    private record Targets(UUID index, UUID episode) {}

    static class Workload {
        final CountDownLatch processStarted = new CountDownLatch(1);
        final CountDownLatch indexStarted = new CountDownLatch(1);

        List<JobHandler> handlers() {
            return List.of(handler(Job.KIND_VERIFY, 500, processStarted),
                    handler(Job.KIND_INDEX_BUILD, 500, indexStarted),
                    handler(Job.KIND_EXTERNAL_RESOLVE, 40, new CountDownLatch(0)));
        }

        private JobHandler handler(String kind, long latencyMs, CountDownLatch started) {
            return new JobHandler() {
                @Override
                public String kind() {
                    return kind;
                }

                @Override
                public JobResult run(JobContext context) throws InterruptedException {
                    started.countDown();
                    Thread.sleep(latencyMs);
                    return JobResult.success("workload-complete");
                }
            };
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class WorkloadConfiguration {
        @Bean
        @ServiceConnection
        PostgreSQLContainer workloadPostgres() {
            return new PostgreSQLContainer(
                    DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"));
        }

        @Bean
        @ServiceConnection
        RabbitMQContainer workloadRabbit() {
            return new RabbitMQContainer(DockerImageName.parse("rabbitmq:4-management"));
        }

        @Bean
        Workload mixedWorkload() {
            return new Workload();
        }

        @Bean
        @Primary
        JobExecutor mixedWorkloadExecutor(JobRepository jobs, OutboxRepository outbox, ObjectMapper mapper,
                                          MangaShelfProperties props, TransactionTemplate tx, JobMetrics metrics,
                                          Workload workload) {
            return new JobExecutor(jobs, outbox, mapper, props, tx, metrics, workload.handlers());
        }
    }
}
