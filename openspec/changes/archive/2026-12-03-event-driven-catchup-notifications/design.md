## Context

Wave 2-A 在 `ingestion` 落地了事务性通用领域事件 Outbox（`outbox_events` `event_kind='DOMAIN'`）、`mangashelf.events` TopicExchange 与 `consumed_domain_events` 消费者幂等去重表；Wave 1 建立了 7 条零例外 ArchUnit 门禁且确认 `library` 是全仓纯叶子模块（无其他业务模块依赖 `library`）。Wave 3-B 将持久化站内追更通知归属 `library` 模块，实现零循环依赖、零跨模块 `Repository` 引用的第二个事件驱动纵向切片。

## Goals / Non-Goals

**Goals:**
- 数据库级约束保障持久化通知的完整性与幂等去重：`user_notifications` 具备 `user_id` 外键、`kind`/`target_type` `CHECK` 约束、`(user_id, dedupe_key)` 唯一索引与未读部分索引。
- 批量目录同步零 Outbox 放大：仅对「既有条目且 `episode_count` 严格递增且存在 `WATCHING` 收藏用户」发射 `external.anime_catalog.episodes_updated`。
- 扇出与查询双端执行实时可见性与权限过滤：私有或已撤回作品绝不向非所有者泄漏通知或计入未读数。
- 消费者复用 `DomainEventInboxService`（独立消费组 `notification-fanout`），在事务提交后再手动 ACK RabbitMQ，毒消息进既有 `content.dlq`，支持 `mangashelf.events.notifications-enabled=false` 一键回滚。

**Non-Goals:**
- 不做邮件/站外 Push/WebSocket 推送，聚焦持久化站内通知收件箱与已读管理；
- 不在本轮改造前端 UI（后端 API 契约先行稳定并通过容器集成测试验收，前端可按需接入）。

## Decisions

### D1：模块归属与严格 DAG 边界
- 持久化通知归属 `com.mangashelf.library`（`NotificationRepository`、`NotificationService`、`NotificationController`、`NotificationEventConsumer`），沿用 `/api/v1/me/**` 路由前缀，天然受既有 `SecurityConfig` 登录认证保护。
- 遵循 `ADR-001` 决策 4：`NotificationRepository` 是 `user_notifications` 唯一写所有者，仅对 `favorites`、`works`、`chapters`、`external_catalog_items` 执行只读 `SELECT`/`JOIN`（与既有 `FavoriteRepository` 保持一致），不引入任何跨模块 `*Repository` 引用。

### D2：目录同步精准事件触发（防 Outbox 放大）
- `ExternalCatalogRepository.upsert` 通过 PostgreSQL CTE（`WITH prev AS (SELECT id, episode_count FROM external_catalog_items WHERE source_id = ? AND vod_id = ?) ... RETURNING id, work_id, (SELECT episode_count FROM prev) AS prev_episode_count, episode_count, EXISTS(...) AS has_watching_favorites`）在单条 SQL 中无额外往返地获取旧集数、新集数与是否存在 `WATCHING` 订阅者。
- `CatalogItemWriter.upsertVod` 包裹在短 `TransactionTemplate`（可空兼容无事务单测）内：仅当 `prevEpisodeCount != null && episodeCount > prevEpisodeCount && hasWatchingFavorites` 时发布 `external.anime_catalog.episodes_updated`，保证批量 3,000 条同步时只对极少数真实更新且有人在追的番剧发射事件。

### D3：双层幂等与实时权限边界
- **第一层（消费组事件去重）**：`NotificationEventConsumer` 使用消费组 `notification-fanout` 调用 `DomainEventInboxService.tryRecordIfNewer(CONSUMER_GROUP, event)`，拦截重复投递与乱序旧事件；`aggregateVersion` 统一使用 `DomainEventPublisher` 默认单调递增毫秒版本，避免与其他事件共用聚合 ID 时版本空间冲突。
- **第二层（业务里程碑数据库唯一约束）**：`user_notifications` 以 `(user_id, dedupe_key)` 唯一索引 + `ON CONFLICT DO NOTHING` 保证同一更新里程碑（如 `catalog:<id>:ep:<count>`、`work:<workId>:chapter:<chapterId>`、`work:<workId>:published`）永不重复入箱。
- **实时权限过滤**：扇出时仅向 `favorites.status = 'WATCHING'` 且有权访问的用户写入；读取 `GET /api/v1/me/notifications` 与 `GET /api/v1/me/notifications/unread-count` 时，对 `target_type = 'WORK'` 实时联表 `works` 校验 `(w.visibility = 'PUBLIC' AND w.status = 'PUBLISHED') OR w.owner_id = n.user_id`，撤回或转私有即刻隐藏。

## Risks / Trade-offs

- [同事务内 `CatalogItemWriter.upsertVod` 同步追加 `external_episodes` 若抛异常曾被 `try/catch` 吞掉] → 仅将 `catalogItems.upsert` 与条件性 `domainEvents.publish` 放入写事务，`syncExistingEpisodesIfNeeded` 保持在事务外最佳努力执行，避免单条剧集解析异常回滚整个目录 upsert。
- [既有单测直接用 2 参/4 参构造 `CatalogItemWriter`] → 保留兼容构造器（`domainEvents` / `tx` 可选为 `null`），零破坏既有单测。

## 2026-12-03 二审闭环与实测记录

- 独立二审（`gpt-6.2-astra` / `high`）识别 5 项 Major 与 5 项 Minor，全部完成修正：
  1. **事件携带精确里程碑**：`DomainEventMessage` 末尾新增向后兼容的可选字段 `detailId`（章节发布传 `chapterId`）与 `milestoneCount`（番剧更新传触发增长的 `episodeCount`），消除乱序发布章节漏发与连续/回落集数标题失真。
  2. **按 `eventId` 去重替代聚合版本拦截（修订 D3）**：`DomainEventInboxService` 新增 `claimByEventIdInTransaction` 供 `NotificationEventConsumer` 使用，避免同一作品不同业务里程碑（如 `work.published` 与 `chapter.published`）乱序到达时被误判为 `STALE_VERSION` 丢弃；业务里程碑去重继续由 `(user_id, dedupe_key)` 唯一索引兜底。
  3. **物化作品单收藏权限隔离**：`NotificationRepository.fanOutCatalogEpisodeUpdated` 拆分直接收藏公开目录（`target_type='ANIME_CATALOG'`）与仅收藏物化作品（`target_type='WORK'`，`target_id=work_id`），后者的扇出、列表、未读计数与已读更新均受 `works` 实时可见性过滤约束，同时保留直接目录收藏者的独立订阅。
  4. **最小权限鉴权**：`SecurityConfig` 限制 `/api/v1/me/notifications/**` 仅允许交互式浏览器会话访问，外部受限 `TokenAuthentication`（Bearer API Token）一律返回 `403 FORBIDDEN`，访客全端点返回 `401 UNAUTHENTICATED`。
  5. **PG18 `RETURNING OLD/NEW`、严格语义校验、同快照读与显式参数报错**：`ExternalCatalogRepository.upsert` 改用 PostgreSQL 18 原生 `RETURNING OLD.episode_count, NEW.episode_count`；`NotificationEventConsumer` 消费前严格校验 `(routingKey, eventType, aggregateType, action, detailId/milestoneCount)` 组合；`NotificationService.list` 使用只读 `REPEATABLE READ` 事务确保未读数与列表来自同一快照，并对越界 `limit` 显式返回 `400 INVALID_LIMIT`；`compose.yaml` 透传 `MANGASHELF_EVENTS_NOTIFICATIONS_ENABLED` 与 `MANGASHELF_EVENTS_SEARCH_SYNC_ENABLED`，`.github/workflows/ci.yml` 纳管 `NotificationEventOutboxIT`。
- 全量实测：`server/mvnw -f server/pom.xml -B test` **189/189 通过**（耗时 `01:41 min`，ArchUnit 7/7 零例外）。详见证验报告 `docs/validation/event-driven-catchup-notifications.md`。
