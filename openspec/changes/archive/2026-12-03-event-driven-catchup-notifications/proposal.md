## Why

对照 `docs/BACKEND_AUDIT.md` §6（§14.5）与 §8 路线，当前追更提醒仅支持请求时按需查询（`CatchUp`）与 `.ics` 日历，缺少由 Wave 2-A 通用领域事件 Outbox 驱动的**持久化站内追更通知**能力：
- 用户在追（`favorites.status = 'WATCHING'`）的外部番剧目录新增集数，或收藏的站内作品发布新章节/正式发布时，无法异步沉淀可追踪、可已读、跨终端一致的站内通知；
- 缺少数据库级去重约束与消费端幂等去重，也缺少在读取与扇出两端同步校验内容实时可见性（撤回/转私有不泄密）的持久化通知闭环。

本变更作为 **Wave 3-B**，复用 Wave 2-A 的事务性通用领域事件 Outbox、`mangashelf.events` 主题交换机与 `consumed_domain_events` 去重机制，落地完整的持久化站内追更通知切片。

## What Changes

1. **增量 Flyway 迁移 `V42__user_notifications.sql`**：
   - 新增 `user_notifications` 表，含外键 `user_id REFERENCES users(id) ON DELETE CASCADE`、`kind` 与 `target_type` 数据库 `CHECK` 约束、`(user_id, dedupe_key)` 唯一索引（数据库级防重）以及未读部分索引 `WHERE read_at IS NULL`。
2. **领域事件精准发布（`external` + `catalog`）**：
   - `ExternalCatalogRepository.upsert` 通过 PostgreSQL CTE 返回更新前 `prev_episode_count`、更新后 `episode_count` 与是否存在在追收藏（`has_watching_favorites`）；`CatalogItemWriter` 仅在「既有条目集数真实增长且存在在追用户」时，于同事务向 `outbox_events` 发布 `external.anime_catalog.episodes_updated`，避免批量目录同步放大 Outbox。
   - `CatalogService.publishRevision` 在发布事务内发布 `catalog.chapter.published`（`aggregateType=WORK`、`aggregateId=workId`），与既有 `catalog.work.published` 一起驱动搜索增量刷新与追更通知扇出。
3. **RabbitMQ 独立通知队列与 Worker 幂等扇出消费（`config` + `library`）**：
   - `RabbitTopologyConfig` 新增持久化队列 `domain.notifications`（绑定 `external.anime_catalog.episodes_updated`、`catalog.chapter.published`、`catalog.work.published`，死信路由至既有 `content.dlq`）。
   - `library` 新增 `NotificationEventConsumer`（`@Profile("worker")` + 开关 `mangashelf.events.notifications-enabled:true`）：事务内经 `DomainEventInboxService`（消费组 `notification-fanout`）防重与版本校验后按实时权限与 `WATCHING` 状态扇出写入 `user_notifications`（`ON CONFLICT (user_id, dedupe_key) DO NOTHING`），提交后手动 ACK，毒消息 NACK 进 DLQ，自动还原并清理 `trace_id` MDC。
4. **个人站内通知 REST API（`library`）**：
   - `GET /api/v1/me/notifications`（支持 `unreadOnly`、`limit` 1–100，附 `unreadCount`）
   - `GET /api/v1/me/notifications/unread-count`
   - `POST /api/v1/me/notifications/{id}/read`（归属校验，非本人或不存在返回 `404 NOTIFICATION_NOT_FOUND`）
   - `POST /api/v1/me/notifications/read-all`
   - 全部 `/api/v1/me/notifications/**` 要求登录（访客 `401`）；读取与未读计数均对 `WORK` 目标执行实时可见性过滤（下架或转私有作品立即不对非所有者展示）。

## Capabilities

### Modified Capabilities
- `library-progress`: 新增事件驱动的持久化站内追更通知、数据库级去重、权限实时过滤与已读状态管理需求。

## Impact

- 数据库新增纯增量迁移 `V42__user_notifications.sql`，零破坏既有表结构与现有 HTTP API。
- 严格遵守 Wave 1 建立的 7 条零例外 ArchUnit 门禁（`library` 保持叶子模块，`external`/`catalog` 不依赖 `library`，零跨模块 `Repository`、零 Controller 裸 `JdbcTemplate`）。
- 回滚：设置 `MANGASHELF_EVENTS_NOTIFICATIONS_ENABLED=false`（`mangashelf.events.notifications-enabled=false`）可一键停用通知消费器，不影响业务写入与搜索同步。
