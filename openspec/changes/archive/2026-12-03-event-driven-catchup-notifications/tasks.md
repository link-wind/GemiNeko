## 1. 数据库增量迁移与 RabbitMQ 拓扑

- [x] 1.1 新增 Flyway 迁移 `V42__user_notifications.sql`（`user_notifications` 表、外键、CHECK 约束、`(user_id, dedupe_key)` 唯一索引与未读部分索引）
- [x] 1.2 在 `RabbitTopologyConfig` 新增持久化队列 `domain.notifications` 及 3 条路由绑定（死信至 `content.dlq`），并在 `application.yml` 与 `compose.yaml` 增加并透传 `mangashelf.events.notifications-enabled` 开关

## 2. 领域事件精准发布

- [x] 2.1 扩展 `DomainEventMessage` / `DomainEventPublisher` 支持可选 `detailId` 与 `milestoneCount`；升级 `ExternalCatalogRepository.upsert` 使用 PostgreSQL 18 `RETURNING OLD/NEW` 返回前后集数与权限过滤后的 `hasWatchingFavorites`，在 `CatalogItemWriter.upsertVod` 同事务发布带 `milestoneCount` 的 `external.anime_catalog.episodes_updated`
- [x] 2.2 在 `CatalogService.publishRevision` 发布事务内发布带 `detailId=chapterId` 的 `catalog.chapter.published`（`aggregateType=WORK`，`aggregateId=workId`）

## 3. Worker 幂等扇出与个人通知 API

- [x] 3.1 在 `library` 新增 `NotificationRepository`、`NotificationService`（含只读 `REPEATABLE READ` 同快照读与越界 `limit` 显式 400）、`NotificationController`（配合 `SecurityConfig` 仅允许浏览器会话访问并拒绝受限 Bearer Token 返回 403）与 `@Profile("worker")` 的 `NotificationEventConsumer`（语义校验、按 `eventId` 幂等、物化作品单收藏绑定 `WORK` 权限、`traceId` MDC、毒消息 DLQ 与 Micrometer 指标）

## 4. 真实容器验收、二审与归档

- [x] 4.1 新增单元与真实 PostgreSQL 18 + RabbitMQ 4 集成测试（`NotificationEventOutboxIT` 5/5 与 `NotificationControllerTest` 3/3），覆盖连续集数增长/回落/重投、乱序章节与逆序里程碑、物化作品单收藏与直接目录收藏权限分离、撤回/转私有实时隐藏、访客 401、Bearer Token 403、越界 `limit` 400、跨用户 404 及畸形/语义无效消息进 DLQ
- [x] 4.2 跑通全量后端测试（189/189，含 ArchUnit 7/7）与独立二审评审（`gpt-6.2-astra` / `high`），同步 `library-progress` 主规范，撰写 `docs/validation/event-driven-catchup-notifications.md` 并归档变更
