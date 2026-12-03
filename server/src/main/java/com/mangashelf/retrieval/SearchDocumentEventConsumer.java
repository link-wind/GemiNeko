package com.mangashelf.retrieval;

import com.mangashelf.config.RabbitTopologyConfig;
import com.mangashelf.config.TraceContext;
import com.mangashelf.ingestion.DomainEventInboxService;
import com.mangashelf.ingestion.DomainEventMessage;
import com.rabbitmq.client.Channel;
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
import java.nio.charset.StandardCharsets;

/**
 * 领域事件搜索文档增量投影消费者（Wave 2-A）：
 * 1) 损坏 JSON 或缺少关键字段的毒消息直接 NACK(requeue=false) 进 content.dlq；
 * 2) 在单一数据库事务内执行收件箱幂等去重 + 乱序版本校验 + search_documents 权威投影；
 * 3) 数据库事务成功提交后才 ACK RabbitMQ；
 * 4) 可通过 mangashelf.events.search-sync-enabled=false 随时停用回滚。
 */
@Component
@Profile("worker")
@ConditionalOnProperty(name = "mangashelf.events.search-sync-enabled", havingValue = "true", matchIfMissing = true)
public class SearchDocumentEventConsumer {

    static final String CONSUMER_GROUP = "search-document-sync";

    private static final Logger log = LoggerFactory.getLogger(SearchDocumentEventConsumer.class);

    private final DomainEventInboxService inbox;
    private final SearchDocumentSyncService syncService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate tx;

    public SearchDocumentEventConsumer(DomainEventInboxService inbox,
                                       SearchDocumentSyncService syncService,
                                       ObjectMapper objectMapper,
                                       TransactionTemplate tx) {
        this.inbox = inbox;
        this.syncService = syncService;
        this.objectMapper = objectMapper;
        this.tx = tx;
    }

    @RabbitListener(queues = RabbitTopologyConfig.QUEUE_DOMAIN_SEARCH_SYNC, ackMode = "MANUAL")
    public void onDomainEvent(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        DomainEventMessage event;
        try {
            event = objectMapper.readValue(
                    new String(message.getBody(), StandardCharsets.UTF_8), DomainEventMessage.class);
            if (event == null || event.eventId() == null || event.eventType() == null
                    || event.aggregateType() == null || event.aggregateId() == null) {
                throw new IllegalArgumentException("missing required fields in DomainEventMessage");
            }
        } catch (Exception e) {
            log.error("poison domain event detected, routing to DLQ: {}", e.getMessage());
            channel.basicNack(tag, false, false);
            return;
        }

        try {
            handleEvent(event);
            channel.basicAck(tag, false);
        } catch (Exception e) {
            log.error("domain event {} ({} {}) projection failed, routing to DLQ",
                    event.eventId(), event.eventType(), event.aggregateId(), e);
            channel.basicNack(tag, false, false);
        }
    }

    /** 事务内执行幂等去重、乱序拦截与权威搜索文档增量同步（还原上游 trace_id 贯穿异步日志）。 */
    public DomainEventInboxService.ClaimOutcome handleEvent(DomainEventMessage event) {
        String prevTrace = MDC.get(TraceContext.MDC_TRACE_ID);
        String prevSpan = MDC.get(TraceContext.MDC_SPAN_ID);
        boolean boundTrace = TraceContext.isValidTraceId(event.traceId());
        if (boundTrace) {
            MDC.put(TraceContext.MDC_TRACE_ID, event.traceId());
            MDC.put(TraceContext.MDC_SPAN_ID, TraceContext.newSpanId());
        }
        try {
            return tx.execute(status -> {
                DomainEventInboxService.ClaimOutcome outcome = inbox.claimInTransaction(CONSUMER_GROUP, event);
                if (outcome == DomainEventInboxService.ClaimOutcome.APPLY) {
                    syncService.syncByAggregate(event.aggregateType(), event.aggregateId(), true);
                    log.debug("search document synced for {} {} (event {}, version {})",
                            event.aggregateType(), event.aggregateId(), event.eventId(), event.aggregateVersion());
                } else {
                    log.debug("search document skipped ({}) for {} {} (event {})",
                            outcome, event.aggregateType(), event.aggregateId(), event.eventId());
                }
                return outcome;
            });
        } finally {
            if (boundTrace) {
                if (prevTrace != null) MDC.put(TraceContext.MDC_TRACE_ID, prevTrace);
                else MDC.remove(TraceContext.MDC_TRACE_ID);
                if (prevSpan != null) MDC.put(TraceContext.MDC_SPAN_ID, prevSpan);
                else MDC.remove(TraceContext.MDC_SPAN_ID);
            }
        }
    }
}
