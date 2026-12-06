package com.mangashelf.ingestion;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 异步任务与 Outbox 核心指标（harden-reliable-jobs-and-fault-injection / P1-1）：
 * 复用现有 Actuator Prometheus 暴露端点，不引入额外监控基础设施。
 * Outbox 积压 Gauge 读取后台定时刷新的内存快照，绝不在 Prometheus scrape 线程同步查库，
 * 避免 HikariCP 耗尽时拖慢整次抓取并掩盖 {@code hikaricp_connections_pending} 告警。
 */
@Component
public class JobMetrics {

    private static final Logger log = LoggerFactory.getLogger(JobMetrics.class);

    private final MeterRegistry registry;
    private final OutboxRepository outbox;
    private final Timer outboxConfirmTimer;
    private final Counter leaseRecoveredCounter;
    private final Counter staleLeaseRejectedCounter;
    private final Counter dlqRoutedCounter;
    private final AtomicLong pendingOutbox = new AtomicLong(0L);
    private final AtomicReference<Double> oldestPendingSeconds = new AtomicReference<>(0.0);

    public JobMetrics(MeterRegistry registry, OutboxRepository outbox) {
        this.registry = registry;
        this.outbox = outbox;
        this.outboxConfirmTimer = Timer.builder("mangashelf.outbox.confirm.duration")
                .description("RabbitMQ publisher confirm latency for outbox dispatch")
                .register(registry);
        this.leaseRecoveredCounter = Counter.builder("mangashelf.jobs.lease.recovered")
                .description("Expired job leases recovered and re-dispatched")
                .register(registry);
        this.staleLeaseRejectedCounter = Counter.builder("mangashelf.jobs.lease.stale_rejected")
                .description("Stale worker commits or writes rejected by lease fencing")
                .register(registry);
        this.dlqRoutedCounter = Counter.builder("mangashelf.jobs.dlq.routed")
                .description("Poison messages routed to content.dlq")
                .register(registry);

        Gauge.builder("mangashelf.outbox.pending", pendingOutbox, AtomicLong::get)
                .description("Current count of PENDING outbox events (cached async snapshot)")
                .register(registry);
        Gauge.builder("mangashelf.outbox.oldest_pending_seconds", oldestPendingSeconds, AtomicReference::get)
                .description("Age in seconds of the oldest PENDING outbox event (cached async snapshot)")
                .register(registry);
    }

    /** 独立定时刷新 Outbox 积压快照，失败仅记日志并保留上次快照，绝不阻塞指标抓取线程。 */
    @Scheduled(fixedDelayString = "${mangashelf.jobs.outbox-metrics-refresh-ms:5000}")
    public void refreshOutboxSnapshot() {
        if (outbox == null) {
            return;
        }
        try {
            long pending = Math.max(0L, outbox.countPending());
            double oldest = Math.max(0.0, outbox.oldestPendingAgeSeconds());
            pendingOutbox.set(pending);
            oldestPendingSeconds.set(oldest);
        } catch (Exception e) {
            log.warn("outbox metrics snapshot refresh failed: {}", e.getMessage());
        }
    }

    public void recordOutboxDispatch(String result) {
        Counter.builder("mangashelf.outbox.dispatch.total")
                .tag("result", result)
                .register(registry)
                .increment();
    }

    public void recordOutboxConfirm(Duration duration) {
        outboxConfirmTimer.record(duration);
    }

    public void recordJobOutcome(String kind, String outcome, Duration duration) {
        String safeKind = kind == null ? "unknown" : kind;
        Counter.builder("mangashelf.jobs.total")
                .tag("kind", safeKind)
                .tag("outcome", outcome)
                .register(registry)
                .increment();
        if (duration != null) {
            Timer.builder("mangashelf.jobs.duration")
                    .tag("kind", safeKind)
                    .tag("outcome", outcome)
                    .register(registry)
                    .record(duration);
        }
    }

    public void recordLeaseRecovered() {
        leaseRecoveredCounter.increment();
    }

    public void recordStaleLeaseRejected() {
        staleLeaseRejectedCounter.increment();
    }

    public void recordDlqRouted() {
        dlqRoutedCounter.increment();
    }
}
