package com.mangashelf.ingestion;

import com.mangashelf.catalog.CatalogService;
import com.mangashelf.catalog.Chapter;
import com.mangashelf.catalog.Work;
import com.mangashelf.config.ApiException;
import com.mangashelf.config.RabbitTopologyConfig;
import com.mangashelf.external.anime.CatalogItemWriter;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.library.NotificationService;
import com.mangashelf.storage.Asset;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

class NotificationEventOutboxIT extends ReliabilityContainersBase {

    private static final String QUEUE = RabbitTopologyConfig.QUEUE_DOMAIN_NOTIFICATIONS;
    private static final String GROUP = "notification-fanout";
    private static final String EPISODES_UPDATED = "external.anime_catalog.episodes_updated";
    private static final String CHAPTER_PUBLISHED = "catalog.chapter.published";
    private static final String WORK_PUBLISHED = "catalog.work.published";

    @Autowired private CatalogItemWriter writer;
    @Autowired private CatalogService catalog;
    @Autowired private NotificationService notifications;
    @Autowired private DomainEventPublisher domainEvents;
    @Autowired private JobDispatcher dispatcher;
    @Autowired private OutboxRepository outbox;
    @Autowired private RabbitTemplate rabbit;
    @Autowired private AmqpAdmin amqpAdmin;
    @Autowired private RabbitListenerEndpointRegistry listeners;
    @Autowired private MeterRegistry metrics;
    @Autowired private ObjectMapper mapper;
    @Autowired private TransactionTemplate tx;

    @BeforeEach
    void cleanState() {
        amqpAdmin.purgeQueue(QUEUE, false);
        amqpAdmin.purgeQueue(RabbitTopologyConfig.QUEUE_CONTENT_DLQ, false);
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM consumed_domain_events WHERE consumer_group = ?", GROUP);
        listeners.getListenerContainer(GROUP).start();
    }

    @AfterEach
    void stopConsumer() {
        listeners.getListenerContainer(GROUP).stop();
    }

    @Test
    void episodeBumpsPreserveExactMilestonesEvenUnderBacklogDropAndDuplicates() {
        UUID source = createSource();
        CurrentUser watching = newUser();
        CurrentUser completed = newUser();
        CurrentUser unrelated = newUser();

        // 首次入库不发事件；仅 COMPLETED 收藏更新也不发事件
        sync(source, 11);
        assertEquals(0, outbox.countPending());
        UUID itemId = jdbc.queryForObject("SELECT id FROM external_catalog_items WHERE source_id = ?",
                UUID.class, source);
        favorite(completed, "catalog_item_id", itemId, "COMPLETED");
        sync(source, 12);
        assertEquals(0, outbox.countPending(), "只有已看完收藏时不应发布事件");
        sync(source, 11);
        favorite(watching, "catalog_item_id", itemId, "WATCHING");

        // 事务回滚时目录集数与 Outbox 同时回滚
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            sync(source, 12);
            throw new IllegalStateException("rollback");
        }));
        assertEquals(0, outbox.countPending());
        assertEquals(11, jdbc.queryForObject("SELECT episode_count FROM external_catalog_items WHERE id = ?",
                Integer.class, itemId));

        // 连续增长 11 -> 12 -> 13 积压后再消费，再回落 13 -> 11：第 12 集与第 13 集必须各留一条准确通知
        sync(source, 12);
        sync(source, 13);
        sync(source, 11); // 回落不发事件，且绝不能把消费端通知错写为“更新至第 11 集”
        assertEquals(2, outbox.countPending());
        var ep12Event = mapper.readValue(jdbc.queryForObject("""
                SELECT payload::text FROM outbox_events
                 WHERE event_type = ? AND aggregate_id = ?
                 ORDER BY id ASC LIMIT 1
                """, String.class, EPISODES_UPDATED, itemId), DomainEventMessage.class);
        assertEquals(12, ep12Event.milestoneCount());

        dispatchAndAwait(EPISODES_UPDATED, "processed", 2, 2);

        var page = notifications.list(watching, true, null);
        assertEquals(2, page.unreadCount());
        List<String> titles = page.items().stream().map(NotificationService.NotificationItem::title).toList();
        assertTrue(titles.contains("测试番剧 更新至第 12 集"), "第 12 集里程碑不得丢失: " + titles);
        assertTrue(titles.contains("测试番剧 更新至第 13 集"), "第 13 集里程碑不得丢失: " + titles);
        assertFalse(titles.stream().anyMatch(t -> t.contains("第 11 集")), "回落集数不得误发通知: " + titles);
        assertEquals(0, notifications.unreadCount(completed).unreadCount());
        assertEquals(0, notifications.unreadCount(unrelated).unreadCount());

        // 回落后再次升回 12（新 eventId 但同里程碑 ep:12）+ 同一 eventId 重投：均不得产生重复通知
        double duplicates = count(EPISODES_UPDATED, "duplicate");
        rabbit.convertAndSend(RabbitTopologyConfig.EVENTS_EXCHANGE, EPISODES_UPDATED, ep12Event);
        awaitMetric(EPISODES_UPDATED, "duplicate", duplicates + 1);

        sync(source, 12);
        dispatchAndAwait(EPISODES_UPDATED, "processed", 1, 1);
        assertEquals(2, notifications.list(watching, false, null).items().size());
        assertEquals(2, notifications.unreadCount(watching).unreadCount());
    }

    @Test
    void outOfOrderChaptersAndOutOfOrderMilestonesBothDeliverAccurately() {
        CurrentUser owner = newUser();
        CurrentUser follower = newUser();
        var work = catalog.createWork(owner, "乱序连载作品", "作品简介");
        catalog.patchWork(owner, work.id(),
                new CatalogService.PatchWorkRequest(null, null, Work.VISIBILITY_PUBLIC, null));

        // 预先创建第 1~5 章；先发布第 1 章使作品可发布
        Chapter ch1 = catalog.createChapter(owner, work.id(), "第一章");
        Chapter ch2 = catalog.createChapter(owner, work.id(), "第二章");
        Chapter ch3 = catalog.createChapter(owner, work.id(), "第三章");
        Chapter ch4 = catalog.createChapter(owner, work.id(), "第四章");
        Chapter ch5 = catalog.createChapter(owner, work.id(), "第五章");
        publishReadyRevision(owner, ch1.id());
        catalog.publishWork(owner, work.id());
        // 清掉前置事件以便专心测后续场景
        jdbc.update("DELETE FROM outbox_events");

        favorite(follower, "work_id", work.id(), "WATCHING");

        // 场景 A：先发布第 5 章，再发布第 3 章，积压后一起消费 -> 两章各一条且摘要精准对应各自章节
        publishReadyRevision(owner, ch5.id());
        publishReadyRevision(owner, ch3.id());
        dispatchAndAwait(CHAPTER_PUBLISHED, "processed", 2, 2);

        var itemsAfterChapters = notifications.list(follower, true, null).items();
        assertEquals(2, itemsAfterChapters.size());
        List<String> summaries = itemsAfterChapters.stream()
                .map(NotificationService.NotificationItem::summary).toList();
        assertTrue(summaries.contains("第五章"), "应包含先发布的第五章: " + summaries);
        assertTrue(summaries.contains("第三章"), "后发布的低序号第三章不得漏发: " + summaries);

        // 场景 B：逆序到达——更高版本的第四章事件已处理后，迟到低版本的 work.published 里程碑仍须送达
        publishReadyRevision(owner, ch4.id());
        dispatchAndAwait(CHAPTER_PUBLISHED, "processed", 1, 1);
        long earlierVersion = 1L;
        domainEvents.publish(WORK_PUBLISHED, DomainEventMessage.AGGREGATE_WORK, work.id(),
                earlierVersion, DomainEventMessage.ACTION_UPSERT, null, null);
        dispatchAndAwait(WORK_PUBLISHED, "processed", 1, 1);

        var allFollower = notifications.list(follower, false, null);
        assertEquals(4, allFollower.unreadCount());
        assertTrue(allFollower.items().stream().anyMatch(n -> "WORK_PUBLISHED".equals(n.kind())),
                "不同业务里程碑的迟到作品发布事件不得被聚合版本误判为 STALE 丢弃");
    }

    @Test
    void materializedCatalogSeparatesDirectCatalogFromWorkOnlyPermissions() {
        UUID source = createSource();
        CurrentUser owner = newUser();
        CurrentUser directOnly = newUser();
        CurrentUser workOnly = newUser();
        CurrentUser both = newUser();

        // 创建公开已发布作品并与外部番剧目录条目物化绑定
        var work = catalog.createWork(owner, "物化番剧作品", "简介");
        catalog.patchWork(owner, work.id(),
                new CatalogService.PatchWorkRequest(null, null, Work.VISIBILITY_PUBLIC, null));
        Chapter ch1 = catalog.createChapter(owner, work.id(), "序章");
        publishReadyRevision(owner, ch1.id());
        catalog.publishWork(owner, work.id());
        jdbc.update("DELETE FROM outbox_events");

        sync(source, 11);
        UUID itemId = jdbc.queryForObject("SELECT id FROM external_catalog_items WHERE source_id = ?",
                UUID.class, source);
        jdbc.update("UPDATE external_catalog_items SET work_id = ? WHERE id = ?", work.id(), itemId);

        favorite(directOnly, "catalog_item_id", itemId, "WATCHING");
        favorite(workOnly, "work_id", work.id(), "WATCHING");
        favorite(both, "catalog_item_id", itemId, "WATCHING");
        favorite(both, "work_id", work.id(), "WATCHING");

        // 11 -> 12：三类用户各得 1 条；其中 workOnly 的通知目标绑定为 WORK，directOnly/both 绑定为 ANIME_CATALOG
        sync(source, 12);
        dispatchAndAwait(EPISODES_UPDATED, "processed", 1, 1);

        var directNotice = notifications.list(directOnly, true, null).items().getFirst();
        var workOnlyNotice = notifications.list(workOnly, true, null).items().getFirst();
        var bothItems = notifications.list(both, true, null).items();
        assertEquals("ANIME_CATALOG", directNotice.targetType());
        assertEquals("WORK", workOnlyNotice.targetType());
        assertEquals(work.id(), workOnlyNotice.targetId());
        assertEquals(1, bothItems.size(), "双收藏用户不得收到重复通知");
        assertEquals("ANIME_CATALOG", bothItems.getFirst().targetType());

        // 作品转私有/撤回后：workOnly 立即看不到通知且无法标记已读；directOnly 与 both 仍保留公开目录订阅
        catalog.withdrawWork(owner, work.id());
        jdbc.update("DELETE FROM outbox_events");
        assertEquals(0, notifications.unreadCount(workOnly).unreadCount());
        assertTrue(notifications.list(workOnly, false, null).items().isEmpty());
        assertNotFound(workOnly, workOnlyNotice.id());
        assertEquals(0, notifications.markAllRead(workOnly).marked());
        assertEquals(1, notifications.unreadCount(directOnly).unreadCount());
        assertEquals(1, notifications.unreadCount(both).unreadCount());

        // 作品仍撤回期间再升至 13 集：workOnly 绝不再生成新行；directOnly 与 both 正常收到第 13 集
        sync(source, 13);
        dispatchAndAwait(EPISODES_UPDATED, "processed", 1, 1);
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM user_notifications WHERE user_id = ?", Integer.class, workOnly.id()),
                "失去作品访问权的 work-only 订阅者不得再被扇出新通知");
        assertEquals(2, notifications.unreadCount(directOnly).unreadCount());
        assertEquals(2, notifications.unreadCount(both).unreadCount());
    }

    @Test
    void workPublishAndChapterPublishRespectOwnershipAndCurrentVisibility() {
        CurrentUser owner = newUser();
        CurrentUser follower = newUser();
        CurrentUser other = newUser();
        var work = catalog.createWork(owner, "测试作品", "作品简介");
        catalog.patchWork(owner, work.id(),
                new CatalogService.PatchWorkRequest(null, null, Work.VISIBILITY_PUBLIC, null));
        Chapter ch1 = catalog.createChapter(owner, work.id(), "首章");
        publishReadyRevision(owner, ch1.id());
        favorite(owner, "work_id", work.id(), "WATCHING");

        dispatchAndAwait(CHAPTER_PUBLISHED, "processed", 3, 1);
        assertTrue(notifications.list(owner, false, null).items().isEmpty());
        catalog.publishWork(owner, work.id());
        dispatchAndAwait(WORK_PUBLISHED, "processed", 1, 1);
        favorite(follower, "work_id", work.id(), "WATCHING");
        var published = notifications.list(owner, true, null).items().getFirst();
        assertEquals("WORK_PUBLISHED", published.kind());
        assertEquals("作品简介", published.summary());

        Chapter ch2 = catalog.createChapter(owner, work.id(), "第二章");
        publishReadyRevision(owner, ch2.id());
        dispatchAndAwait(CHAPTER_PUBLISHED, "processed", 1, 1);
        var page = notifications.list(follower, true, null);
        assertEquals(1, page.unreadCount());
        var notice = page.items().getFirst();
        assertEquals("WORK_CHAPTER_PUBLISHED", notice.kind());
        assertEquals("第二章", notice.summary());
        assertNotFound(other, notice.id());

        catalog.patchWork(owner, work.id(),
                new CatalogService.PatchWorkRequest(null, null, Work.VISIBILITY_PRIVATE, null));
        Chapter ch3 = catalog.createChapter(owner, work.id(), "私有章节");
        publishReadyRevision(owner, ch3.id());
        dispatchAndAwait(CHAPTER_PUBLISHED, "processed", 2, 1);
        assertEquals(0, notifications.unreadCount(follower).unreadCount());
        assertTrue(notifications.list(follower, false, null).items().isEmpty());
        assertNotFound(follower, notice.id());
        assertEquals(0, notifications.markAllRead(follower).marked());
        assertTrue(notifications.list(owner, false, null).items().stream()
                .anyMatch(item -> item.summary().equals("私有章节")));

        notifications.markRead(owner, published.id());
        var firstRead = notifications.list(owner, false, null).items().stream()
                .filter(item -> item.id().equals(published.id())).findFirst().orElseThrow().readAt();
        assertNotNull(firstRead);
        notifications.markRead(owner, published.id());
        var ownerPage = notifications.list(owner, true, null);
        assertEquals(2, ownerPage.unreadCount());
        assertEquals(ownerPage.unreadCount(), notifications.markAllRead(owner).marked());
        assertEquals(0, notifications.unreadCount(owner).unreadCount());
        var allItems = notifications.list(owner, false, null).items();
        assertEquals(3, allItems.size());
        assertEquals(firstRead, allItems.stream()
                .filter(item -> item.id().equals(published.id())).findFirst().orElseThrow().readAt());
    }

    @Test
    void malformedAndSemanticallyInvalidMessagesReachRealDeadLetterQueue() throws Exception {
        double epDlq = count(EPISODES_UPDATED, "dlq");
        double chDlq = count(CHAPTER_PUBLISHED, "dlq");
        int beforeInbox = jdbc.queryForObject(
                "SELECT count(*) FROM consumed_domain_events WHERE consumer_group = ?", Integer.class, GROUP);

        // 1. 损坏 JSON & 缺少必填字段
        for (String body : new String[]{"{bad-json", "{\"eventType\":\"" + EPISODES_UPDATED + "\"}"}) {
            rabbit.send(RabbitTopologyConfig.EVENTS_EXCHANGE, EPISODES_UPDATED,
                    new Message(body.getBytes(StandardCharsets.UTF_8)));
            Message dead = rabbit.receive(RabbitTopologyConfig.QUEUE_CONTENT_DLQ, 5000);
            assertNotNull(dead);
        }
        // 2. 语义无效：ep 更新缺 milestoneCount / 章节发布缺 detailId / 路由键与事件类型不匹配
        var missingMilestone = new DomainEventMessage(UUID.randomUUID(), EPISODES_UPDATED, 1,
                DomainEventMessage.AGGREGATE_ANIME_CATALOG, UUID.randomUUID(), 10L,
                java.time.Instant.now(), DomainEventMessage.ACTION_UPSERT, null, null, null);
        rabbit.convertAndSend(RabbitTopologyConfig.EVENTS_EXCHANGE, EPISODES_UPDATED, missingMilestone);
        assertNotNull(rabbit.receive(RabbitTopologyConfig.QUEUE_CONTENT_DLQ, 5000));

        var missingChapterId = new DomainEventMessage(UUID.randomUUID(), CHAPTER_PUBLISHED, 1,
                DomainEventMessage.AGGREGATE_WORK, UUID.randomUUID(), 11L,
                java.time.Instant.now(), DomainEventMessage.ACTION_UPSERT, null, null, null);
        rabbit.convertAndSend(RabbitTopologyConfig.EVENTS_EXCHANGE, CHAPTER_PUBLISHED, missingChapterId);
        assertNotNull(rabbit.receive(RabbitTopologyConfig.QUEUE_CONTENT_DLQ, 5000));

        var mismatchedRouting = new DomainEventMessage(UUID.randomUUID(), WORK_PUBLISHED, 1,
                DomainEventMessage.AGGREGATE_WORK, UUID.randomUUID(), 12L,
                java.time.Instant.now(), DomainEventMessage.ACTION_UPSERT, null, null, null);
        rabbit.convertAndSend(RabbitTopologyConfig.EVENTS_EXCHANGE, CHAPTER_PUBLISHED, mismatchedRouting);
        assertNotNull(rabbit.receive(RabbitTopologyConfig.QUEUE_CONTENT_DLQ, 5000));

        awaitMetric(EPISODES_UPDATED, "dlq", epDlq + 3);
        awaitMetric(CHAPTER_PUBLISHED, "dlq", chDlq + 2);
        int afterInbox = jdbc.queryForObject(
                "SELECT count(*) FROM consumed_domain_events WHERE consumer_group = ?", Integer.class, GROUP);
        assertEquals(beforeInbox, afterInbox, "语义无效消息不得污染 consumed_domain_events");
    }

    private UUID createSource() {
        UUID source = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO external_sources (id, name, base_url, rules)
                VALUES (?, ?, 'https://example.test', '{}')
                """, source, source.toString());
        return source;
    }

    private void dispatchAndAwait(String eventType, String result, int dispatched, int expectedDelta) {
        double previous = count(eventType, result);
        assertEquals(dispatched, dispatcher.dispatchBatch(Duration.ofSeconds(30)));
        awaitMetric(eventType, result, previous + expectedDelta);
        assertEquals(0, outbox.countPending());
    }

    private void awaitMetric(String eventType, String result, double expected) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertEquals(expected, count(eventType, result)));
    }

    private double count(String eventType, String result) {
        var counter = metrics.find("mangashelf.notifications.fanout.total")
                .tags("event_type", eventType, "result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private void assertNotFound(CurrentUser user, UUID notificationId) {
        var error = assertThrows(ApiException.class, () -> notifications.markRead(user, notificationId));
        assertEquals(404, error.getStatus());
        assertEquals("NOTIFICATION_NOT_FOUND", error.getCode());
    }

    private CurrentUser newUser() {
        return new CurrentUser(createTestUser(), "reader", "USER");
    }

    private void favorite(CurrentUser user, String targetColumn, UUID target, String status) {
        jdbc.update("INSERT INTO favorites (id, user_id, " + targetColumn + ", status) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(), user.id(), target, status);
    }

    private void sync(UUID source, int episodes) {
        String urls = IntStream.rangeClosed(1, episodes)
                .mapToObj(i -> i + "$https://example.test/" + i)
                .collect(Collectors.joining("#"));
        writer.upsertVod(source, mapper.createObjectNode().put("vod_id", 1).put("vod_name", "测试番剧")
                .put("vod_play_from", "test").put("vod_play_url", urls).put("vod_remarks", "  "));
    }

    private void publishReadyRevision(CurrentUser owner, UUID chapterId) {
        UUID asset = assets.insertVerified(owner.id(), "uploads/" + chapterId, Asset.KIND_ORIGINAL,
                "application/zip", 1024L, "0".repeat(64), null);
        UUID revision = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO chapter_revisions (id, chapter_id, revision_no, source_asset_id, status, page_count)
                VALUES (?, ?, 1, ?, 'READY', 1)
                """, revision, chapterId, asset);
        catalog.publishRevision(owner, revision);
    }
}
