## Why

对照 `docs/BACKEND_AUDIT.md` §5、§6、§8，在完成模块化单体边界（Wave 1）与领域事件/韧性/缓存治理（Wave 2）后，后端运行时资源治理仍存在三类明确缺口：
1. **数据库连接池与 Worker 队列配额未按运行角色显式预算**：API 与 Worker 均沿用 HikariCP 默认 10 连接，未区分交互式低延迟 API 与批处理型 Worker 的连接预算；`JobConsumer` 仅对 `content.resolve` 暴露了并发配额，`content.process` 与 `content.index` 缺少显式配置项；
2. **多实例定时任务缺乏显式跨实例互斥**：`ScheduledSyncService` 与 `BilibiliReaderService.prune()` 在多副本部署时会同时扫描/清理共享目录；虽然有数据库幂等键兜底，但缺少区分「被对端持有」与「Redis 降级」的分布式互斥锁；
3. **缺少可复现的两项关键运行时对照实验数据**：尚未在真实 PostgreSQL 18 + RabbitMQ 4 上实测「大批量计算积压不拖慢交互解析」的混合负载隔离效果，也尚未在 Java 25 + Spring Boot 4.1.2 上完成「平台线程 vs 虚拟线程无上游限流 vs 虚拟线程 + 韧性限流」三组对照实验并沉淀选型 ADR。

本变更作为 **Wave 3-A**，在零 Flyway DDL 与零外部 HTTP API 变动的前提下，落地按运行角色的连接池/队列预算、多实例定时任务互斥保护，以及可复现的两项真实对照实验。

## What Changes

1. **按运行角色显式配置 HikariCP 连接池与 Worker 队列并发配额（`server/src/main/resources` + `ingestion`）**：
   - 在 `application.yml` 补齐显式默认 HikariCP 参数、`spring.threads.virtual.enabled` 环境变量开关（`MANGASHELF_VIRTUAL_THREADS_ENABLED`）及 `mangashelf.jobs.{resolve,process,index}-concurrency` 队列配额配置；
   - 新增 `application-api.yml`（API 角色连接池预算：默认 `maximum-pool-size=16`、`minimum-idle=4`、`connection-timeout=3000ms`），扩展 `application-worker.yml`（Worker 角色连接池预算：默认 `maximum-pool-size=8`、`minimum-idle=2`、`connection-timeout=10000ms`），全部支持环境变量覆写；
   - `JobConsumer` 为 `content.process` 与 `content.index` 消费者显式接入 `${mangashelf.jobs.process-concurrency:1}` 与 `${mangashelf.jobs.index-concurrency:1}`。
2. **多实例定时任务分布式互斥（`config` + `external` + `external.manga`）**：
   - `SharedCacheHelper` 新增 `LockAttempt`（区分 `ACQUIRED(token)` / `HELD_BY_OTHER` / `DEGRADED`），避免把 Redis 故障误判为「已被其他实例加锁」；
   - `ScheduledSyncService`（`syncCatalogIfStale`、`syncBangumiIfStale`）与 `BilibiliReaderService`（`@Scheduled` `scheduledPrune`，与启动自检解耦）接入该互斥锁：抢到锁执行并在 `finally` 中 Lua CAS 解锁；被对端持有则跳过；无 Redis 或 Redis 降级时安全回落原本地逻辑与 DB 幂等键兜底。
3. **两项可复现真实对照实验与选型 ADR**：
   - 新增真实容器集成测试 `WorkerMixedWorkloadIsolationIT`（PostgreSQL 18 + RabbitMQ 4）：在 `content.process` / `content.index` 大批量慢任务积压期间，同时投递交互式 `content.resolve` 任务，实测并断言交互解析延迟不受批处理队头阻塞；
   - 新增三组对照基准测试 `VirtualThreadsComparisonIT`（Java 25 + 真实嵌入式 Tomcat + HikariCP + 本地慢上游桩）：对比「平台线程（max-threads=16）」「虚拟线程无上游限流」「虚拟线程 + `ProviderResilienceGuard` 限流」三组的吞吐、延迟、上游峰值并发与本地健康接口稳定性；
   - 依据实测数据沉淀 `docs/adr/ADR-002-role-pools-and-virtual-threads.md` 与 `docs/validation/configure-role-pools-and-workload-experiments.md`。

## Capabilities

无数据库迁移与外部 HTTP 契约破坏（`skip_specs: true`）；所有新增环境变量均提供保守向后兼容默认值。

## Impact

- 零 Flyway 迁移，100% 遵守 7 条零例外 ArchUnit 门禁。
- 回滚：连接池、并发配额与虚拟线程均由配置开关驱动，可随时通过环境变量覆写或 `git revert` 无损回滚。
