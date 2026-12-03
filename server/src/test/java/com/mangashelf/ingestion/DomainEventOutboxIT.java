package com.mangashelf.ingestion;

import com.mangashelf.catalog.CatalogService;
import com.mangashelf.catalog.Work;
import com.mangashelf.config.RabbitTopologyConfig;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.retrieval.SearchDocumentEventConsumer;
import com.mangashelf.retrieval.SearchDocumentRepository;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Wave 2-A 真实 PostgreSQL 18 + RabbitMQ 4 领域事件端到端验收测试：
 * 1) CatalogService 写路径同事务写入 outbox_events -> JobDispatcher 确认投递 -> RabbitMQ domain.search.sync
 *    -> SearchDocumentEventConsumer 增量同步 search_documents；
 * 2) 事务回滚时零 Outbox 记录、零搜索文档副作用；
 * 3) 重复投递严格幂等（DUPLICATE），乱序旧版本事件被拦截（STALE_VERSION）且绝不复活已下架状态；
 * 4) 损坏 JSON 毒消息经 NACK(requeue=false) 路由至 content.dlq。
 */
class DomainEventOutboxIT extends ReliabilityContainersBase {

    @Autowired
    private CatalogService catalogService;

    @Autowired
    private DomainEventPublisher domainEvents;

    @Autowired
    private JobDispatcher dispatcher;

    @Autowired
    private OutboxRepository outbox;

    @Autowired
    private SearchDocumentEventConsumer consumer;

    @Autowired
    private SearchDocumentRepository searchDocs;

    @Autowired
    private RabbitTemplate rabbit;

    @Autowired
    private AmqpAdmin amqpAdmin;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TransactionTemplate tx;

    @BeforeEach
    void cleanState() {
        amqpAdmin.purgeQueue(RabbitTopologyConfig.QUEUE_DOMAIN_SEARCH_SYNC, false);
        amqpAdmin.purgeQueue(RabbitTopologyConfig.QUEUE_CONTENT_DLQ, false);
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM consumed_domain_events");
        jdbc.update("DELETE FROM search_documents");
    }

    @Test
    void workMutationFlowsThroughOutboxAndRabbitMqIntoSearchDocuments() throws Exception {
        UUID ownerId = createTestUser();
        CurrentUser owner = new CurrentUser(ownerId, "author", "USER");
        String originTraceId = "0123456789abcdef0123456789abcdef";
        org.slf4j.MDC.put(com.mangashelf.config.TraceContext.MDC_TRACE_ID, originTraceId);
        Work work;
        try {
            work = catalogService.createWork(owner, "星际异闻录", "太空歌剧与时间循环");
        } finally {
            org.slf4j.MDC.remove(com.mangashelf.config.TraceContext.MDC_TRACE_ID);
        }
        assertEquals(1L, outbox.countPending());

        // 派发器领取 DOMAIN outbox 记录并经 Publisher Confirm 投递至 mangashelf.events
        assertEquals(1, dispatcher.dispatchBatch(Duration.ofSeconds(30)));
        assertEquals(0L, outbox.countPending());

        Message received = rabbit.receive(RabbitTopologyConfig.QUEUE_DOMAIN_SEARCH_SYNC, 3000);
        assertNotNull(received, "领域事件应路由到 domain.search.sync 队列");
        DomainEventMessage decoded = objectMapper.readValue(
                new String(received.getBody(), StandardCharsets.UTF_8), DomainEventMessage.class);
        assertEquals(originTraceId, decoded.traceId(), "W3C trace_id 应经 Outbox 透传至 RabbitMQ 消息");

        Channel channel = mock(Channel.class);
        received.getMessageProperties().setDeliveryTag(42L);
        consumer.onDomainEvent(received, channel);
        verify(channel).basicAck(42L, false);

        // 验证 search_documents 已增量写入且标题/私有可见性与权威表一致
        String indexedTitle = jdbc.queryForObject(
                "SELECT title FROM search_documents WHERE doc_type = 'WORK' AND target_id = ?",
                String.class, work.id());
        Boolean indexedPublic = jdbc.queryForObject(
                "SELECT is_public FROM search_documents WHERE doc_type = 'WORK' AND target_id = ?",
                Boolean.class, work.id());
        assertEquals("星际异闻录", indexedTitle);
        assertEquals(Boolean.FALSE, indexedPublic);

        // 更新作品标题与简介，再次走完 Outbox -> RabbitMQ -> 增量更新
        catalogService.patchWork(owner, work.id(),
                new CatalogService.PatchWorkRequest("星际异闻录·修订版", "全新剧情简介", Work.VISIBILITY_PUBLIC, "rtl"));
        assertEquals(1, dispatcher.dispatchBatch(Duration.ofSeconds(30)));

        Message updatedMsg = rabbit.receive(RabbitTopologyConfig.QUEUE_DOMAIN_SEARCH_SYNC, 3000);
        assertNotNull(updatedMsg);
        updatedMsg.getMessageProperties().setDeliveryTag(43L);
        consumer.onDomainEvent(updatedMsg, channel);
        verify(channel).basicAck(43L, false);

        String updatedTitle = jdbc.queryForObject(
                "SELECT title FROM search_documents WHERE doc_type = 'WORK' AND target_id = ?",
                String.class, work.id());
        assertEquals("星际异闻录·修订版", updatedTitle);
    }

    @Test
    void rolledBackTransactionPublishesZeroOutboxEvents() {
        UUID ownerId = createTestUser();
        UUID phantomWorkId = UUID.randomUUID();

        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            domainEvents.publish("catalog.work.created", DomainEventMessage.AGGREGATE_WORK,
                    phantomWorkId, DomainEventMessage.ACTION_UPSERT);
            throw new IllegalStateException("simulated rollback after publish");
        }));

        assertEquals(0L, outbox.countPending(), "事务回滚后 outbox_events 不得残留记录");
        assertEquals(0L, searchDocs.countAll());
    }

    @Test
    void duplicateAndOutOfOrderEventsAreIdempotentAndNeverResurrectWithdrawnWork() {
        UUID ownerId = createTestUser();
        CurrentUser owner = new CurrentUser(ownerId, "author", "USER");
        Work work = catalogService.createWork(owner, "下架防复活验证作品", "测试乱序事件");
        // 先标记为 PUBLIC + PUBLISHED 并写入初始索引
        jdbc.update("UPDATE works SET visibility = 'PUBLIC', status = 'PUBLISHED' WHERE id = ?", work.id());
        DomainEventMessage publishV10 = new DomainEventMessage(
                UUID.randomUUID(), "catalog.work.published", 1,
                DomainEventMessage.AGGREGATE_WORK, work.id(), 10L, Instant.now(), DomainEventMessage.ACTION_UPSERT);
        assertEquals(DomainEventInboxService.ClaimOutcome.APPLY, consumer.handleEvent(publishV10));
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
                "SELECT is_public FROM search_documents WHERE doc_type = 'WORK' AND target_id = ?",
                Boolean.class, work.id()));

        // 下架（v20）
        catalogService.withdrawWork(owner, work.id());
        DomainEventMessage withdrawV20 = new DomainEventMessage(
                UUID.randomUUID(), "catalog.work.withdrawn", 1,
                DomainEventMessage.AGGREGATE_WORK, work.id(), 20L, Instant.now(), DomainEventMessage.ACTION_UPSERT);
        assertEquals(DomainEventInboxService.ClaimOutcome.APPLY, consumer.handleEvent(withdrawV20));
        assertEquals(Boolean.FALSE, jdbc.queryForObject(
                "SELECT is_public FROM search_documents WHERE doc_type = 'WORK' AND target_id = ?",
                Boolean.class, work.id()));

        // 重复投递同一 eventId（v20）-> DUPLICATE
        assertEquals(DomainEventInboxService.ClaimOutcome.DUPLICATE, consumer.handleEvent(withdrawV20));

        // 乱序迟到的旧版本事件（v15 < 20，新 eventId）-> STALE_VERSION，不得复活为公开
        DomainEventMessage staleV15 = new DomainEventMessage(
                UUID.randomUUID(), "catalog.work.published", 1,
                DomainEventMessage.AGGREGATE_WORK, work.id(), 15L, Instant.now(), DomainEventMessage.ACTION_UPSERT);
        assertEquals(DomainEventInboxService.ClaimOutcome.STALE_VERSION, consumer.handleEvent(staleV15));
        assertEquals(Boolean.FALSE, jdbc.queryForObject(
                "SELECT is_public FROM search_documents WHERE doc_type = 'WORK' AND target_id = ?",
                Boolean.class, work.id()));
    }

    @Test
    void poisonDomainEventIsRejectedToDlq() throws Exception {
        MessageProperties props = new MessageProperties();
        props.setDeliveryTag(99L);
        Message poison = new Message("{bad-json".getBytes(StandardCharsets.UTF_8), props);
        Channel channel = mock(Channel.class);

        consumer.onDomainEvent(poison, channel);

        verify(channel).basicNack(99L, false, false);
    }
}
