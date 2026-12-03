package com.mangashelf.library;

import com.mangashelf.config.RabbitTopologyConfig;
import com.mangashelf.config.TraceContext;
import com.mangashelf.ingestion.DomainEventInboxService;
import com.mangashelf.ingestion.DomainEventMessage;
import com.rabbitmq.client.Channel;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;

@Component
@Profile("worker")
@ConditionalOnProperty(name = "mangashelf.events.notifications-enabled", havingValue = "true", matchIfMissing = true)
public class NotificationEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(NotificationEventConsumer.class);
    private static final String CONSUMER_GROUP = "notification-fanout";

    private final DomainEventInboxService inbox;
    private final NotificationService notifications;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate tx;
    private final MeterRegistry metrics;

    public NotificationEventConsumer(DomainEventInboxService inbox, NotificationService notifications,
                                     ObjectMapper objectMapper, TransactionTemplate tx, MeterRegistry metrics) {
        this.inbox = inbox;
        this.notifications = notifications;
        this.objectMapper = objectMapper;
        this.tx = tx;
        this.metrics = metrics;
    }

    @RabbitListener(id = CONSUMER_GROUP, queues = RabbitTopologyConfig.QUEUE_DOMAIN_NOTIFICATIONS, ackMode = "MANUAL")
    public void onDomainEvent(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        String routingKey = message.getMessageProperties().getReceivedRoutingKey();
        String eventType = metricEventType(routingKey);
        DomainEventMessage event;
        try {
            event = objectMapper.readValue(message.getBody(), DomainEventMessage.class);
            validateNotificationEvent(event, routingKey);
            eventType = metricEventType(event.eventType());
        } catch (RuntimeException e) {
            log.warn("通知事件消息格式或语义无效，转入死信队列: {}", e.getMessage());
            channel.basicNack(tag, false, false);
            record(eventType, "dlq");
            return;
        }

        var previousMdc = MDC.getCopyOfContextMap();
        try {
            if (TraceContext.isValidTraceId(event.traceId())) {
                MDC.put(TraceContext.MDC_TRACE_ID, event.traceId());
                MDC.put(TraceContext.MDC_SPAN_ID, TraceContext.newSpanId());
            }

            boolean processed;
            try {
                processed = Boolean.TRUE.equals(tx.execute(status -> {
                    // 按 eventId 防重（不按聚合最大版本丢弃不同业务里程碑），业务去重由 (user_id, dedupe_key) 保障
                    boolean claimed = inbox.claimByEventIdInTransaction(CONSUMER_GROUP, event);
                    if (claimed) {
                        notifications.fanOutForEvent(event);
                    }
                    return claimed;
                }));
            } catch (RuntimeException e) {
                log.error("通知事件 {} 扇出失败，转入死信队列", event.eventId(), e);
                channel.basicNack(tag, false, false);
                record(eventType, "dlq");
                return;
            }
            channel.basicAck(tag, false);
            record(eventType, processed ? "processed" : "duplicate");
        } finally {
            if (previousMdc == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(previousMdc);
            }
        }
    }

    private static void validateNotificationEvent(DomainEventMessage event, String routingKey) {
        if (event == null || event.eventId() == null || event.eventType() == null || event.eventType().isBlank()
                || event.aggregateId() == null || event.aggregateType() == null || event.aggregateType().isBlank()
                || event.schemaVersion() != DomainEventMessage.CURRENT_SCHEMA_VERSION
                || event.aggregateVersion() <= 0 || event.occurredAt() == null
                || !DomainEventMessage.ACTION_UPSERT.equals(event.action())) {
            throw new IllegalArgumentException("领域事件基础字段无效");
        }
        if (routingKey != null && !routingKey.isBlank() && !routingKey.equals(event.eventType())) {
            throw new IllegalArgumentException("路由键与事件类型不匹配");
        }
        switch (event.eventType()) {
            case NotificationService.EPISODES_UPDATED -> {
                if (!DomainEventMessage.AGGREGATE_ANIME_CATALOG.equals(event.aggregateType())
                        || event.milestoneCount() == null || event.milestoneCount() <= 0) {
                    throw new IllegalArgumentException("番剧集数更新事件缺少有效聚合类型或里程碑集数");
                }
            }
            case NotificationService.CHAPTER_PUBLISHED -> {
                if (!DomainEventMessage.AGGREGATE_WORK.equals(event.aggregateType()) || event.detailId() == null) {
                    throw new IllegalArgumentException("章节发布事件缺少有效聚合类型或章节 ID");
                }
            }
            case NotificationService.WORK_PUBLISHED -> {
                if (!DomainEventMessage.AGGREGATE_WORK.equals(event.aggregateType())) {
                    throw new IllegalArgumentException("作品发布事件聚合类型不匹配");
                }
            }
            default -> throw new IllegalArgumentException("不支持的通知事件类型: " + event.eventType());
        }
    }

    private static String metricEventType(String eventType) {
        return switch (eventType) {
            case NotificationService.EPISODES_UPDATED, NotificationService.CHAPTER_PUBLISHED,
                 NotificationService.WORK_PUBLISHED -> eventType;
            case null, default -> "unknown";
        };
    }

    private void record(String eventType, String result) {
        metrics.counter("mangashelf.notifications.fanout.total", "event_type", eventType, "result", result)
                .increment();
    }
}
