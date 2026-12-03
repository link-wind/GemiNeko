package com.mangashelf.ingestion;

import com.mangashelf.config.TraceContext;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 事务性领域事件发布器（Wave 2-A）：
 * 参与调用方当前数据库事务向 outbox_events 写入 DOMAIN 记录；
 * 业务事务回滚则事件记录一同回滚，绝不发出幽灵通知。
 */
@Service
public class DomainEventPublisher {

    private final OutboxRepository outbox;
    private final ObjectMapper objectMapper;
    private final AtomicLong monotonicVersion = new AtomicLong();

    public DomainEventPublisher(OutboxRepository outbox, ObjectMapper objectMapper) {
        this.outbox = outbox;
        this.objectMapper = objectMapper;
    }

    /** 在当前事务中发布领域事件，自动分配单调递增版本（毫秒级 + 进程内严格递增防同毫秒碰撞）。 */
    public UUID publish(String eventType, String aggregateType, UUID aggregateId, String action) {
        return publish(eventType, aggregateType, aggregateId, nextVersion(), action, null, null);
    }

    /** 在当前事务中发布带精准业务里程碑（如 chapterId / episodeCount）的领域事件。 */
    public UUID publish(String eventType, String aggregateType, UUID aggregateId, String action,
                        UUID detailId, Integer milestoneCount) {
        return publish(eventType, aggregateType, aggregateId, nextVersion(), action, detailId, milestoneCount);
    }

    /** 在当前事务中发布指定 aggregateVersion 的领域事件（便于乱序验证与显式版本透传）。 */
    public UUID publish(String eventType, String aggregateType, UUID aggregateId,
                        long aggregateVersion, String action) {
        return publish(eventType, aggregateType, aggregateId, aggregateVersion, action, null, null);
    }

    public UUID publish(String eventType, String aggregateType, UUID aggregateId,
                        long aggregateVersion, String action,
                        UUID detailId, Integer milestoneCount) {
        UUID eventId = UUID.randomUUID();
        DomainEventMessage message = new DomainEventMessage(
                eventId,
                eventType,
                DomainEventMessage.CURRENT_SCHEMA_VERSION,
                aggregateType,
                aggregateId,
                aggregateVersion,
                Instant.now(),
                action == null ? DomainEventMessage.ACTION_UPSERT : action,
                TraceContext.currentTraceId(),
                detailId,
                milestoneCount);
        String payload;
        try {
            payload = objectMapper.writeValueAsString(message);
        } catch (Exception e) {
            throw new IllegalStateException("domain event serialization failed", e);
        }
        outbox.insertDomainEvent(eventId, eventType, DomainEventMessage.CURRENT_SCHEMA_VERSION,
                aggregateType, aggregateId, aggregateVersion, payload);
        return eventId;
    }

    private long nextVersion() {
        long now = System.currentTimeMillis();
        return monotonicVersion.updateAndGet(prev -> Math.max(now, prev + 1));
    }
}
