## Why

当前 `outbox_events` 强绑定 `job_id NOT NULL`，只能派发异步任务通知；站内作品、动画与物化目录发生创建、编辑、发布、下架变更时，统一检索表 `search_documents` 不会自动增量刷新，需要管理员手动触发全量 `POST /api/v1/search/documents/sync`。

按照 `BACKEND_MIGRATION.md` §4（Wave 2：可靠事件与第一个业务纵向切片），本变更复用既有事务性 Outbox、发布确认派发器与 RabbitMQ 拓扑，以纯增量扩展方式支持通用领域事件，并落地首个端到端可靠事件消费切片——**`search_documents` 增量投影同步**。

## What Changes

1. **增量 Flyway 迁移 `V41__domain_event_outbox.sql`**：
   - 放宽 `outbox_events.job_id` 为可空，新增 `event_kind`（`JOB` / `DOMAIN`，默认 `JOB`）、`event_id`、`event_type`、`schema_version`、`aggregate_type`、`aggregate_id`、`aggregate_version` 及数据库级 `CHECK` 约束与部分唯一索引；完全兼容既有任务派发行。
   - 新增消费者幂等去重表 `consumed_domain_events`，按 `(consumer_group, event_id)` 主键防重，并按 `(consumer_group, aggregate_type, aggregate_id, aggregate_version)` 拦截乱序旧事件。
2. **领域事件发布与派发基础设施（`ingestion` + `config`）**：
   - 在 `RabbitTopologyConfig` 新增持久化主题交换机 `mangashelf.events` 与队列 `domain.search.sync`（绑定 `catalog.#` / `animation.#` / `external.#`，死信路由至既有 `content.dlq`）。
   - 新增 `DomainEventMessage`、`DomainEventPublisher`（参与调用方当前数据库事务写入 `outbox_events`，事务回滚则零事件发出）与 `DomainEventInboxService`（幂等去重 + 乱序版本检查）。
   - 扩展 `OutboxRepository` 与 `JobDispatcher`，按 `event_kind` 分流派发任务消息或领域事件，复用既有租约互斥、Publisher Confirm、指数退避重试与 Micrometer 指标。
3. **搜索文档增量投影与关键写路径接入（`retrieval` / `catalog` / `animation` / `external`）**：
   - `SearchDocumentSyncService` 新增按单条 `WORK` / `ANIMATION` / `ANIME_CATALOG` / `MANGA_CATALOG` 的增量同步方法（实时读权威状态，缺行自动删文档，状态回退/下架自动同步可见性）。
   - 新增 Worker 消费者 `SearchDocumentEventConsumer`（受开关 `mangashelf.events.search-sync-enabled` 控制，默认开启；事务内完成幂等登记 + 文档同步提交后再 ACK RabbitMQ；毒消息路由 DLQ）。
   - 在 `CatalogService`（create/patch/publish/withdraw/updateWorkDescription）、`AnimationService`（create/patch/publishRevision/withdraw）及 `ExternalCatalogService.materialize` 的数据库事务内原子发布领域事件。
4. **真实容器端到端验收**：新增 `DomainEventOutboxIT`（真实 PostgreSQL 18 + RabbitMQ 4），验证同事务提交/回滚、重复投递幂等、乱序旧版本拦截不复活已下架内容、毒消息进 DLQ 与端到端搜索文档增量刷新。

## Capabilities

无外部 HTTP 契约破坏（`skip_specs: true`）；手动全量同步接口与现有任务派发链路 100% 保持兼容。

## Impact

- 数据库新增 `V41__domain_event_outbox.sql`（纯增量 expand，旧列与旧行语义零破坏）。
- 严格遵守 Wave 1 建立的 7 条零例外 ArchUnit 门禁（0 模块循环、0 跨模块 Repository）。
- 回滚：通过配置 `mangashelf.events.search-sync-enabled=false` 即可关闭新消费者，保留 `outbox_events` 数据以便修复后重放或手动触发全量同步。
