package com.mangashelf.ingestion;

import java.time.Instant;
import java.util.UUID;

/**
 * 通用领域事件消息信封（Wave 2-A）：
 * 携带全局 eventId、schemaVersion 与 aggregateVersion，供消费端执行数据库级去重与乱序拦截。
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
        String traceId) {

    public DomainEventMessage(UUID eventId, String eventType, int schemaVersion,
                              String aggregateType, UUID aggregateId, long aggregateVersion,
                              Instant occurredAt, String action) {
        this(eventId, eventType, schemaVersion, aggregateType, aggregateId, aggregateVersion,
                occurredAt, action, null);
    }

    public static final int CURRENT_SCHEMA_VERSION = 1;
    public static final String ACTION_UPSERT = "UPSERT";
    public static final String ACTION_DELETE = "DELETE";

    public static final String AGGREGATE_WORK = "WORK";
    public static final String AGGREGATE_ANIMATION = "ANIMATION";
    public static final String AGGREGATE_ANIME_CATALOG = "ANIME_CATALOG";
    public static final String AGGREGATE_MANGA_CATALOG = "MANGA_CATALOG";
}
