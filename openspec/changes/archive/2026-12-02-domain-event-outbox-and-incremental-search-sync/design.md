## Context

Wave 1（1-A/1-B/1-C）已完成 10 个顶层模块的严格 DAG 边界与零例外 ArchUnit 门禁。Wave 2-A 复用 `ingestion` 既有 Outbox 与 RabbitMQ 基础设施，在不引入独立消息框架的前提下升级支持通用领域事件，并落地「权威写路径 → Outbox → RabbitMQ → 幂等消费者 → `search_documents` 增量投影」第一个完整纵向切片。

## Goals / Non-Goals

**Goals:**
- 数据库事务与领域事件发布强一致：业务写入回滚时绝不产生 Outbox 记录或消费者副作用。
- 消费者具备真实数据库级幂等去重（重复投递仅投影一次）与单调版本防乱序（旧版本事件不得覆盖已下架或更新后的状态），数据库事务提交后才 ACK RabbitMQ。
- 复用既有 `JobDispatcher` 租约领取、Publisher Confirm 与重试退避机制，零额外调度线程开销。
- 通过 `mangashelf.events.search-sync-enabled` 提供即时回滚开关。

**Non-Goals:**
- 批量外部目录抓取（`CatalogSyncHandler` / `MangaCatalogSyncHandler` 单次 upsert 数千条）不逐条发射领域事件，避免 Outbox 放大与单条嵌入风暴；批量抓取继续由批处理同步负责。
- 不在本切片改造外部源 Resilience4j 熔断或 OpenTelemetry 追踪（留待 Wave 2-B）。

## Decisions

### D1：复用 `outbox_events` 表增量扩展（V41），不另建并行 Outbox 派发系统
- 新增 `event_kind IN ('JOB', 'DOMAIN')`（默认 `JOB`），既有任务派发代码无需感知 `DOMAIN` 字段。
- 数据库 `CHECK` 约束强制 `JOB` 行必有 `job_id`，`DOMAIN` 行必有 `event_id`、`event_type`、`aggregate_type`、`aggregate_id`。
- `aggregate_version` 使用单调递增时间戳毫秒值（或事务内递增版本号），消费者不仅检查 `consumed_domain_events` 去重与最大已处理版本，而且投影时直接从数据库读取聚合当前权威状态，双重防止乱序复活已下架内容。

### D2：`DomainEventPublisher` 与 `DomainEventInboxService` 归属 `ingestion` 模块
- 延续 `JobCreationService` 模式：`ingestion` 作为共享事件/任务基础设施层，不依赖任何业务模块；`catalog`、`animation`、`external`、`retrieval` 均单向依赖 `ingestion`，完全保持 10 模块严格 DAG 与零跨模块 `Repository` 门禁。

### D3：消费者事务与 RabbitMQ 手动 ACK 边界
- `SearchDocumentEventConsumer` 使用 `ackMode = "MANUAL"`：
  1. 解析 `DomainEventMessage` 失败或字段缺失 → `basicNack(..., requeue=false)` 立即路由至 `content.dlq`；
  2. 在 `TransactionTemplate` 内执行 `inbox.tryRecordIfNewer(...)` + `syncService.syncByAggregate(...)`；
  3. 仅当数据库事务成功提交后调用 `channel.basicAck(tag, false)`；
  4. 若投影抛异常，事务回滚（`consumed_domain_events` 不落库），记录告警并 `basicNack(..., requeue=false)` 送入 DLQ 避免无限阻塞队列，运维可通过全量同步或 DLQ 重放兜底。

## Risks / Trade-offs

- [部分调用方方法此前未显式包裹 `TransactionTemplate`] → 为 `CatalogService`（`createWork`、`patchWork`、`publishWork`、`withdrawWork`、`updateWorkDescription`）与 `AnimationService`（`create`、`patch`、`withdraw`）的写操作包裹短事务，确保业务写与 `domainEvents.publish(...)` 同事务提交/回滚。
- [Worker 端增量计算 Embedding 时若未配置 ONNX 模型] → `SearchDocumentSyncService` 已天然兼容 `embeddingModelProvider.getIfAvailable() == null`（仅刷新字面索引与可见性，不报错）。

## 实测与落地记录（2026-12-02）

- **全量构建与容器验收**：`server/mvnw -f server/pom.xml -B clean test` **142/142 通过**（耗时 `52.311 s`），`V41__domain_event_outbox.sql` 在真实 PostgreSQL 18（`pgvector:pg18`）顺利迁移；`DomainEventOutboxIT`（4/4）与既有 `OutboxReliabilityIT`、`WorkerLeaseFencingIT`、`HybridSearchBenchmarkIT` 全部通过；7 条零例外 ArchUnit 门禁全部通过。详见证验报告 `docs/validation/domain-event-outbox-and-incremental-search-sync.md`。
