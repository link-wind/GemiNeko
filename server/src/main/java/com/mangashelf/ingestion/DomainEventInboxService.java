package com.mangashelf.ingestion;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 领域事件消费者幂等收件箱（Wave 2-A）：
 * 必须在消费者业务投影的同一数据库事务内调用；
 * 1) 按 (consumer_group, event_id) 主键去重，重复投递直接跳过；
 * 2) 若同一聚合已处理过严格更新的 aggregate_version，拒绝旧版本事件回写（防乱序复活已下架状态）。
 */
@Service
public class DomainEventInboxService {

    public enum ClaimOutcome {
        /** 首次收到且版本最新，可执行投影。 */
        APPLY,
        /** event_id 已处理过，幂等忽略。 */
        DUPLICATE,
        /** 已处理过更新的 aggregate_version，乱序旧事件已登记并忽略。 */
        STALE_VERSION
    }

    private final JdbcTemplate jdbc;

    public DomainEventInboxService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public ClaimOutcome claimInTransaction(String consumerGroup, DomainEventMessage event) {
        Long latestProcessedVersion = jdbc.queryForObject("""
                SELECT MAX(aggregate_version)
                  FROM consumed_domain_events
                 WHERE consumer_group = ?
                   AND aggregate_type = ?
                   AND aggregate_id = ?
                """, Long.class, consumerGroup, event.aggregateType(), event.aggregateId());

        int inserted = jdbc.update("""
                INSERT INTO consumed_domain_events
                    (consumer_group, event_id, aggregate_type, aggregate_id, aggregate_version)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (consumer_group, event_id) DO NOTHING
                """, consumerGroup, event.eventId(), event.aggregateType(),
                event.aggregateId(), event.aggregateVersion());

        if (inserted == 0) {
            return ClaimOutcome.DUPLICATE;
        }
        if (latestProcessedVersion != null && event.aggregateVersion() > 0
                && event.aggregateVersion() < latestProcessedVersion) {
            return ClaimOutcome.STALE_VERSION;
        }
        return ClaimOutcome.APPLY;
    }

    /**
     * 按 (consumer_group, event_id) 纯事件幂等登记（不按聚合最大版本拦截）：
     * 适用于通知扇出等不同业务里程碑并存的消费组（如作品发布与新章发布乱序到达均须送达，
     * 业务去重由下游 (user_id, dedupe_key) 唯一索引保障）。
     */
    public boolean claimByEventIdInTransaction(String consumerGroup, DomainEventMessage event) {
        int inserted = jdbc.update("""
                INSERT INTO consumed_domain_events
                    (consumer_group, event_id, aggregate_type, aggregate_id, aggregate_version)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (consumer_group, event_id) DO NOTHING
                """, consumerGroup, event.eventId(), event.aggregateType(),
                event.aggregateId(), event.aggregateVersion());
        return inserted > 0;
    }
}
