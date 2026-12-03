package com.mangashelf.ingestion;

import java.time.Instant;
import java.util.UUID;

/**
 * 通用领域事件消息信封（Wave 2-A / 3-B）：
 * 携带全局 eventId、schemaVersion、aggregateVersion 及可选业务里程碑字段（detailId / milestoneCount），
 * 供消费端执行数据库级去重、乱序拦截与精准通知扇出。
 */
public record DomainEventMessage(
        UUID eventId,
        String eventType,
        int schemaVersion,
        String aggregateType,
        UUID aggregateId,
        long aggregateVersion,
        Instant occurredAt,
        String action,
        String traceId,
        UUID detailId,
        Integer milestoneCount) {

    public DomainEventMessage(UUID eventId, String eventType, int schemaVersion,
                              String aggregateType, UUID aggregateId, long aggregateVersion,
                              Instant occurredAt, String action) {
        this(eventId, eventType, schemaVersion, aggregateType, aggregateId, aggregateVersion,
                occurredAt, action, null, null, null);
    }

    public DomainEventMessage(UUID eventId, String eventType, int schemaVersion,
                              String aggregateType, UUID aggregateId, long aggregateVersion,
                              Instant occurredAt, String action, String traceId) {
        this(eventId, eventType, schemaVersion, aggregateType, aggregateId, aggregateVersion,
                occurredAt, action, traceId, null, null);
    }

    public static final int CURRENT_SCHEMA_VERSION = 1;
    public static final String ACTION_UPSERT = "UPSERT";
    public static final String ACTION_DELETE = "DELETE";

    public static final String AGGREGATE_WORK = "WORK";
    public static final String AGGREGATE_ANIMATION = "ANIMATION";
    public static final String AGGREGATE_ANIME_CATALOG = "ANIME_CATALOG";
    public static final String AGGREGATE_MANGA_CATALOG = "MANGA_CATALOG";
}
