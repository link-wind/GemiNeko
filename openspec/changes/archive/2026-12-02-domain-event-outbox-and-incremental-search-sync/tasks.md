## 1. 增量数据库迁移与 RabbitMQ 事件拓扑

- [x] 1.1 新增 `V41__domain_event_outbox.sql`，增量扩展 `outbox_events` 支持通用领域事件并新增消费者去重表 `consumed_domain_events`
- [x] 1.2 在 `RabbitTopologyConfig` 新增 `mangashelf.events` 主题交换机与 `domain.search.sync` 队列及 DLQ 绑定，配置默认开关 `mangashelf.events.search-sync-enabled`

## 2. 领域事件发布、派发与幂等收件箱

- [x] 2.1 在 `ingestion` 新增 `DomainEventMessage`、`DomainEventPublisher` 与 `DomainEventInboxService`，扩展 `OutboxRepository` 与 `JobDispatcher` 支持 `DOMAIN` 事件发布确认派发

## 3. 搜索文档增量同步与权威写路径接入

- [x] 3.1 在 `SearchDocumentSyncService` 补充单聚合增量同步能力，新增 `SearchDocumentEventConsumer` 实现事务内幂等去重、乱序拦截、权威投影与提交后 ACK
- [x] 3.2 在 `CatalogService`、`AnimationService`、`ExternalCatalogService` 写路径事务内发布领域事件

## 4. 真实容器验收、全量测试与归档

- [x] 4.1 新增 `DomainEventOutboxIT`（真实 PostgreSQL + RabbitMQ）验证同事务提交/回滚、重复投递幂等、乱序不复活已下架内容、毒消息进 DLQ 与端到端搜索增量刷新
- [x] 4.2 运行全量后端测试（含 7 条零例外 ArchUnit 门禁）与 OpenSpec 校验，撰写 `docs/validation/domain-event-outbox-and-incremental-search-sync.md` 并归档变更
