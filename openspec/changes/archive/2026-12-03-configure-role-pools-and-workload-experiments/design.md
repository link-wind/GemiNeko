## Context

`MangaShelfApplication` 通过 `--mangashelf.role=api|worker`（或 `MANGASHELF_ROLE`）激活同名 Spring profile，实现「单一 Java 工程、两种运行角色」。Wave 3-A 利用 Spring Boot profile 配置文件将 API 与 Worker 的数据库连接池预算与队列配额显式化，并补齐多实例定时任务互斥与两项运行时对照实验。

## Goals / Non-Goals

**Goals:**
- API 与 Worker 角色具备清晰、可环境变量调优的 HikariCP 连接池预算（`mangashelf-api` 默认 16、`mangashelf-worker` 默认 8），便于多副本部署精确估算总 DB 连接数；
- Worker 三个队列（`content.resolve` / `content.process` / `content.index`）全部拥有显式并发配额配置；
- 多实例定时任务在 Redis 可用时互斥单副本执行、Redis 故障或未启用时优雅降级不丢调度；
- 用真实容器与真实嵌入式 Web 服务器产出可复现的混合负载隔离数据与 Java 25 虚拟线程三组对照数据，形成书面 ADR-002。

**Non-Goals:**
- 不在无压测数据支撑前草率开启所有异步执行器的全局虚拟线程改造，一切默认开关值基于本次三组实测数据决策并记录在 ADR-002；
- 不引入 ShedLock / Quartz 等额外数据库调度框架（已有 `SharedCacheHelper` Lua CAS 锁 + DB 任务幂等键，符合 `AGENTS.md` 精简原则）。

## Decisions

### D1：分角色 Spring Profile 连接池预算（`application-api.yml` / `application-worker.yml`）
- `application.yml` 提供通用安全兜底（`pool-name=mangashelf-default`、`maximum-pool-size=12`、`minimum-idle=2`、`connection-timeout=5000ms`），保证无显式 profile 的单测/基准测试直接可用。
- `application-api.yml`：`pool-name=mangashelf-api`、`maximum-pool-size=${MANGASHELF_API_DB_POOL_MAX:16}`、`minimum-idle=${MANGASHELF_API_DB_POOL_MIN_IDLE:4}`、`connection-timeout=${MANGASHELF_API_DB_CONN_TIMEOUT_MS:3000}`（面向高并发短事务与快速失败）。
- `application-worker.yml`：保留 `spring.flyway.enabled=false`，配置 `pool-name=mangashelf-worker`、`maximum-pool-size=${MANGASHELF_WORKER_DB_POOL_MAX:8}`、`minimum-idle=${MANGASHELF_WORKER_DB_POOL_MIN_IDLE:2}`、`connection-timeout=${MANGASHELF_WORKER_DB_CONN_TIMEOUT_MS:10000}`（匹配默认 `resolve=2 + process=1 + index=1 + outbox/recovery` 的轻量连接需求，避免多 Worker 副本抢占 API 连接）。

### D2：`SharedCacheHelper.LockAttempt` 精确区分三态
- 新增 `public record LockAttempt(LockStatus status, String token)`（`LockStatus { ACQUIRED, HELD_BY_OTHER, DEGRADED }`）与 `tryLockWithStatus(String key, Duration ttl)`：
  - `Boolean.TRUE.equals(ok)` → `ACQUIRED(token)`
  - `Boolean.FALSE.equals(ok)` → `HELD_BY_OTHER`
  - `Exception` / `redis == null` → `DEGRADED`（并照常计入 `mangashelf.redis.failures`）
- 原 `tryLock(key, ttl)` 委托给 `tryLockWithStatus` 保持 100% 向后兼容。
- `ScheduledSyncService` 与 `BilibiliReaderService.scheduledPrune()` 仅在 `HELD_BY_OTHER` 时跳过，在 `ACQUIRED` 时于 `finally` 调用 `unlock(key, token)`，在 `DEGRADED` 或无 Redis 时继续执行原逻辑（分别由任务幂等键和进程内 `synchronized(maintenance)` 兜底）。

### D3：可复现的两项对照实验
- `WorkerMixedWorkloadIsolationIT`：使用真实 PostgreSQL 18 + RabbitMQ 4 启动实际 `JobConsumer`（`resolve=2, process=1, index=1`）+ `JobDispatcher` + 测试 `JobHandler` 桩，制造 `content.process`（6 个 500ms 慢任务）与 `content.index`（3 个 500ms 慢任务）积压，同时提交 4 个 40ms 交互式 `content.resolve` 任务，验证全部交互任务在批处理远未消化前即低延迟完成。
- `VirtualThreadsComparisonIT`：在 Java 25 下依次启动 3 个轻量嵌入式 Tomcat Spring Boot 上下文（共用同一本地慢上游 HTTP 桩，模拟 60ms 上游 I/O 延迟 + 本地快路径健康接口，使用 64 并发请求压测），实测对比：
  1. 平台线程（`server.tomcat.threads.max=16`, `spring.threads.virtual.enabled=false`）；
  2. 虚拟线程无限流（`spring.threads.virtual.enabled=true`, `resilience=false`）；
  3. 虚拟线程 + `ProviderResilienceGuard` 限流（`spring.threads.virtual.enabled=true`, `resilience=true`, `maxConcurrency=8`）。
  验证组 B 吞吐提升但上游峰值并发打满（64），组 C 既保持本地快路径低延迟零阻塞又将上游峰值并发严格钳制在配额（≤ 8）内。

## Risks / Trade-offs

- [实验测试若参数过大可能拉长 CI 时长] → 控制单组对照在 2–5 秒内完成（全量测试增量控制在 15 秒内），同时保留清晰可复现的并发比例与真实 Tomcat/Hikari/RabbitMQ 机制。
- [多角色 profile 配置测试需确保不影响既有 `@ActiveProfiles("worker")` 与无 profile 测试] → 通过 `application.yml` 提供公共默认值，`application-api.yml` / `application-worker.yml` 仅覆写本角色参数。

## 2026-12-03 实测记录

- Java 25 下运行全量后端测试，通过 180 项，失败、错误和跳过均为 0，ArchUnit 通过 7 项。两项新增实验耗时分别为 8.358 秒和 3.853 秒，包含各自容器启动和清理。
- 混合负载实验使用独立 PostgreSQL 18、RabbitMQ 4 和真实 Worker 监听器。4 个交互任务的 p95 为 99.01 ms，9 个批任务的 p95 为 3066.88 ms。最后一个交互任务分别比处理队列和索引队列清空早 2946.60 ms 和 1417.33 ms。延迟以数据库中的任务创建时间和成功状态更新时间计算。
- 平台线程、虚拟线程、虚拟线程加并发配额三组的上游峰值并发分别为 16、48、8，本地数据库读取 p95 分别为 188.91、3.54、6.22 ms。每组 128 次慢请求和 64 次本地读取均成功。三组慢请求吞吐分别为 247.46、637.28、126.98 req/s。以上为本机固定负载的单轮观测。
- 手动消费的可靠性测试在每个测试类结束后关闭上下文，并由测试显式调用派发器。全量测试发现 Spring Test 恢复缓存上下文时会启动监听器，独立重建上下文时首次定时扫描也可能抢先派发上一测试类的数据。

## 2026-12-03 二审闭环与最终复验记录

- 独立二审（`gpt-6.2-astra` / `high`）闭环：`BilibiliReaderService` 维护锁升级为 `ReentrantLock`（`scheduledPrune` 先 `tryLock()` 本地锁再取 Redis 50s 租约，并设 40s 软截止与 `NoSuchFileException` 容错）；`SharedCacheHelper.tryLockWithStatus` 补全 `redis==null` 与空响应降级计数；`compose.yaml` 与 `deploy/compose.multi.yaml` 全量透传角色连接池、队列并发与虚拟线程环境变量；`.github/workflows/ci.yml` 纳管全部 6 项容器集成测试；`WorkerMixedWorkloadIsolationIT` 补充空载基线对照；`VirtualThreadsComparisonIT` 统一三组 `ready=8` 注入触发并分离成功吞吐/延迟与拒绝率。
- 最终全量复验：`server/mvnw -f server/pom.xml -B test` **181/181 通过**（`01:34 min`，ArchUnit 7/7 零例外）：
  - `WorkerMixedWorkloadIsolationIT`：空载基线 `resolve` p50 `54.18 ms` / p95 `99.43 ms`；批处理积压期间 `mixed resolve` p50 `57.16 ms` / p95 `103.66 ms`（`process+index` p95 `3081.81 ms`，交互侧早 `2952.33 ms` / `1418.54 ms` 完成）。
  - `VirtualThreadsComparisonIT`：组 A（平台线程）本地 DB 读 ok p95 `187.46 ms` / 上游峰值 `16` / Hikari pending `7`；组 B（虚拟线程）ok p95 `6.28 ms` / 上游峰值 `48` / pending `2`；组 C（虚拟线程 + Bulkhead=8）ok p95 `5.14 ms` / 上游峰值 `8` / pending `0`。
- 选型结论沉淀至 `docs/adr/ADR-002-role-pools-and-virtual-threads.md`，完整报告见 `docs/validation/configure-role-pools-and-workload-experiments.md`。
