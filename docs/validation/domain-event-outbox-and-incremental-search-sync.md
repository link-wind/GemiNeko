# Wave 2-A 验证报告：通用领域事件 Outbox 与搜索文档增量同步

> 变更：`domain-event-outbox-and-incremental-search-sync`
> 日期：2026-12-02
> 环境：macOS / OpenJDK 25.0.5.0.3 / Spring Boot 4.1.2 / PostgreSQL 18 (pgvector:pg18) / RabbitMQ 4-management / ArchUnit 1.4.2
> 范围：新增纯增量 Flyway 迁移 `V41__domain_event_outbox.sql`，零破坏既有任务派发与 HTTP API 契约。

---

## 1. 交付能力清单

1. **数据库增量扩展（`V41__domain_event_outbox.sql`）**：
   - `outbox_events` 放宽 `job_id` 可空并新增 `event_kind`（`JOB`/`DOMAIN`，默认 `JOB`）、`event_id`、`event_type`、`schema_version`、`aggregate_type`、`aggregate_id`、`aggregate_version`、数据库 `CHECK` 约束与 `event_id` 部分唯一索引；既有 `JOB` 行零变更兼容。
   - 新增消费者幂等去重与乱序检查表 `consumed_domain_events`（主键 `(consumer_group, event_id)` + 聚合版本降序索引）。
2. **领域事件发布与派发基础设施**：
   - `RabbitTopologyConfig` 新增持久化 `TopicExchange("mangashelf.events")` 与队列 `domain.search.sync`（绑定 `catalog.#` / `animation.#` / `external.#`，死信路由至既有 `content.dlq`）。
   - `ingestion.DomainEventMessage` / `DomainEventPublisher` / `DomainEventInboxService`：事件随调用方业务事务同写同滚；`JobDispatcher` 复用租约互斥、Publisher Confirm 与指数退避重试统一派发 `JOB` 与 `DOMAIN` 记录。
3. **搜索文档增量投影与写路径接入**：
   - `retrieval.SearchDocumentSyncService` 新增 `syncByAggregate`（支持 `WORK`/`ANIMATION`/`ANIME_CATALOG`/`MANGA_CATALOG` 单聚合实时权威刷新与缺行删除）。
   - `retrieval.SearchDocumentEventConsumer`（`@Profile("worker")` + 开关 `mangashelf.events.search-sync-enabled:true`）：事务内完成幂等去重、乱序版本校验与搜索文档投影，提交后再手动 ACK；毒消息 NACK 进 `content.dlq`。
   - `CatalogService`（create/patch/publish/withdraw/updateWorkDescription）、`AnimationService`（create/patch/publishRevision/withdraw）与 `ExternalCatalogService.materialize` 已在数据库事务内原子发布领域事件。

---

## 2. 自动化验证结果

```bash
JAVA_HOME="/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home" \
  server/mvnw -f server/pom.xml -B clean test
```

- **结果**：`Tests run: 142, Failures: 0, Errors: 0, Skipped: 0`（总耗时 `52.311 s`，退出码 `0`）。
- **新增真实容器端到端验收（`DomainEventOutboxIT`，4/4 通过）**：
  1. `workMutationFlowsThroughOutboxAndRabbitMqIntoSearchDocuments`：验证 `CatalogService.createWork` / `patchWork` 同事务落 `outbox_events` → `JobDispatcher` Publisher Confirm 投递至 RabbitMQ `domain.search.sync` → `SearchDocumentEventConsumer` 增量刷新 `search_documents` 并提交后 ACK。
  2. `rolledBackTransactionPublishesZeroOutboxEvents`：验证事务回滚后 `outbox_events` 与 `search_documents` 均零残留。
  3. `duplicateAndOutOfOrderEventsAreIdempotentAndNeverResurrectWithdrawnWork`：验证已下架作品重复投递 `eventId` 返回 `DUPLICATE`，迟到乱序旧版本（v15 < v20）返回 `STALE_VERSION` 且绝不将下架作品复活为公开。
  4. `poisonDomainEventIsRejectedToDlq`：验证损坏 JSON 经 `basicNack(tag, false, false)` 路由至 `content.dlq`。
- **架构门禁与回归**：`ArchitectureRulesTest` 7/7 零例外通过（0 模块循环、0 跨模块 Repository、0 Controller 裸 `JdbcTemplate`）；`OutboxReliabilityIT`、`WorkerLeaseFencingIT`、`HybridSearchBenchmarkIT` 全部零回归通过。

---

## 3. 回滚与已知限制

- **一键开关回滚**：设置 `MANGASHELF_EVENTS_SEARCH_SYNC_ENABLED=false`（`mangashelf.events.search-sync-enabled=false`）即可停用新消费者，保留 `outbox_events` 与队列消息，修复后可重放或通过既有 `POST /api/v1/search/documents/sync` 兜底全量同步。
- **批量外源抓取策略**：`CatalogSyncHandler` / `MangaCatalogSyncHandler` 单次 upsert 数千条目录，刻意不逐条发射单聚合事件以避免 Outbox 放大与嵌入计算风暴，继续由批处理同步按需刷新。
