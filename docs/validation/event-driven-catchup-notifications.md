# Wave 3-B 验证报告：领域事件驱动的持久化站内追更通知

> 变更：`event-driven-catchup-notifications`  
> 日期：2026-12-03  
> 环境：macOS / OpenJDK 25.0.5 / Spring Boot 4.1.2 / PostgreSQL 18 (`pgvector:pg18`) / RabbitMQ 4 (`rabbitmq:4-management`) / ArchUnit 1.4.2  
> 范围：新增纯增量 Flyway 迁移 `V42__user_notifications.sql` 与 `/api/v1/me/notifications/**` 端点，零破坏既有契约，100% 遵守 7 条零例外 ArchUnit 门禁。

---

## 1. 交付能力清单

1. **增量数据库表与约束（`V42__user_notifications.sql`）**：
   - 新增 `user_notifications` 表，包含 `user_id REFERENCES users(id) ON DELETE CASCADE`、`kind` / `target_type` `CHECK` 约束、`(user_id, dedupe_key)` 唯一索引（数据库级业务里程碑防重）及未读部分索引 `idx_user_notifications_user_unread (user_id, created_at DESC) WHERE read_at IS NULL`。
2. **精确里程碑领域事件与防 Outbox 放大（`ingestion` + `external` + `catalog`）**：
   - `DomainEventMessage` 末尾新增向后兼容的可选 `detailId`（章节 ID）与 `milestoneCount`（触发增长的集数）。
   - `ExternalCatalogRepository.upsert` 采用 PostgreSQL 18 原生 `RETURNING OLD.episode_count, NEW.episode_count` 精准识别并发更新前后的集数增量及存在有权访问的在追订阅者；`CatalogItemWriter.upsertVod` 仅对「既有条目集数严格增长且有人在追」同事务发布 `external.anime_catalog.episodes_updated`，批量同步无 Outbox 放大。
   - `CatalogService.publishRevision` 在发布事务内发布携带 `detailId=chapterId` 的 `catalog.chapter.published`。
3. **独立通知队列与 Worker 幂等扇出（`config` + `library`）**：
   - `RabbitTopologyConfig` 新增持久化队列 `domain.notifications` 绑定 3 条路由键并配置死信至 `content.dlq`；`application.yml` 与 `compose.yaml` 暴露并透传 `MANGASHELF_EVENTS_NOTIFICATIONS_ENABLED`（默认 `true`）。
   - `NotificationEventConsumer`（`@Profile("worker")`）：消费前严格校验 `(routingKey, eventType, aggregateType, action, detailId/milestoneCount)` 语义组合（非法直接 NACK 进 `content.dlq` 不污染 inbox）；经 `DomainEventInboxService.claimByEventIdInTransaction`（消费组 `notification-fanout`）按 `eventId` 幂等去重；事务内完成扇出写入并在提交后手动 ACK，同时透传并清理 `trace_id` MDC、暴露 `mangashelf.notifications.fanout.total` 指标。
   - 权限隔离：直接收藏公开目录条目的在追用户写入 `target_type='ANIME_CATALOG'`；仅收藏物化后作品的用户写入 `target_type='WORK'`（`target_id=work_id`），在扇出与全部读/写 API 中受 `works` 实时可见性约束。
4. **个人通知收件箱 REST API（`library` + `identity`）**：
   - `GET /api/v1/me/notifications`（只读 `REPEATABLE READ` 事务保证列表与未读计数同快照一致；`limit` 默认 `30`，显式越界返回 `400 INVALID_LIMIT`）
   - `GET /api/v1/me/notifications/unread-count`
   - `POST /api/v1/me/notifications/{id}/read`（归属 + 可见性校验，未命中返回 `404 NOTIFICATION_NOT_FOUND`，成功 `204`）
   - `POST /api/v1/me/notifications/read-all`
   - `SecurityConfig` 限制 `/api/v1/me/notifications/**` 仅放行交互式浏览器会话（访客返回 `401 UNAUTHENTICATED`，受限 Bearer API Token 返回 `403 FORBIDDEN`，会话写请求强制 CSRF）。

---

## 2. 独立二审与闭环记录

- 编码实现：委派 Codex（`gpt-6.2-sol`，`reasoningEffort=medium`）完成初版实现并通过 187 项测试。
- 独立二审：委派 Codex（`gpt-6.2-astra`，`reasoningEffort=high`）执行只读评审，识别 5 项 Major（事件缺精确 `chapterId` / `episodeCount`、消费组按聚合版本误丢不同里程碑、仅收藏物化作品用户失权后仍见目录通知、受限 Bearer Token 可读写个人收件箱）与 5 项 Minor（Compose 回滚开关透传、PG18 `RETURNING OLD/NEW`、语义校验、同快照读、`limit` 越界显式 400），已全部修复并补充真实容器回归用例。

---

## 3. 自动化验证结果

```bash
JAVA_HOME="/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home" \
  server/mvnw -f server/pom.xml -B test
```

- **结果**：`Tests run: 189, Failures: 0, Errors: 0, Skipped: 0`（总耗时 `01:41 min`，退出码 `0`）。
- **核心新增用例**：
  - `NotificationEventOutboxIT`（5/5，真实 PostgreSQL 18 + RabbitMQ 4）：
    1. `episodeBumpsPreserveExactMilestonesEvenUnderBacklogDropAndDuplicates`：首录/仅 `COMPLETED`/回滚均零事件；`11→12→13→11` 积压与回落仍准确生成 12 与 13 两条通知；同 `eventId` 重投与回落重升 12 均零重复。
    2. `outOfOrderChaptersAndOutOfOrderMilestonesBothDeliverAccurately`：先发第 5 章再发第 3 章均准确送达；更高版本章节事件先于低版本作品发布事件到达时两者均成功送达。
    3. `materializedCatalogSeparatesDirectCatalogFromWorkOnlyPermissions`：区分直接目录收藏、仅作品收藏与双收藏，撤回物化作品后 `workOnly` 立即归零且不再被扇出，直接目录收藏保留独立订阅。
    4. `workPublishAndChapterPublishRespectOwnershipAndCurrentVisibility`：验证发布/私有化/撤回实时权限、单条幂等已读保留首次时间与全部已读。
    5. `malformedAndSemanticallyInvalidMessagesReachRealDeadLetterQueue`：验证坏 JSON、缺字段、缺 `milestoneCount`/`detailId`、路由键不匹配均进 `content.dlq` 且零污染 `consumed_domain_events`。
  - `NotificationControllerTest`（3/3）：验证访客全端点 `401`、受限 Bearer Token 全端点 `403`、会话写缺 CSRF `403`、越界 `limit` `400 INVALID_LIMIT`、会话携带 CSRF 正常读/标已读及越权 `404 NOTIFICATION_NOT_FOUND`。
  - `ArchitectureRulesTest`（7/7 零例外）与 `.github/workflows/ci.yml` 容器 IT 清单已更新纳管 `NotificationEventOutboxIT`。
- **Compose 校验**：`MANGASHELF_EVENTS_NOTIFICATIONS_ENABLED=false MANGASHELF_EVENTS_SEARCH_SYNC_ENABLED=false docker compose --profile full config` 实测覆写透传生效。

---

## 4. 回滚方案

- **即时回滚开关**：设置 `MANGASHELF_EVENTS_NOTIFICATIONS_ENABLED=false`（`mangashelf.events.notifications-enabled=false`）可立即停用通知消费器，零影响目录同步、搜索同步与既有书架接口。
