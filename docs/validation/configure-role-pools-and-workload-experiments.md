# Wave 3-A 验证报告：按角色连接池预算、多实例定时互斥与两项运行时对照实验

> 变更：`configure-role-pools-and-workload-experiments`  
> 日期：2026-12-03  
> 环境：macOS / OpenJDK 25.0.5 / Spring Boot 4.1.2 / PostgreSQL 18 (`pgvector:pg18`) / RabbitMQ 4 (`rabbitmq:4-management`) / ArchUnit 1.4.2  
> 范围：零 Flyway DDL 变更、零外部 HTTP API 变更，100% 遵守 7 条零例外 ArchUnit 门禁。

---

## 1. 交付能力清单

1. **按运行角色显式预算 HikariCP 连接池与 Worker 队列并发配额**：
   - `application.yml`（默认 `mangashelf-default`：`max=12 / min-idle=2 / timeout=5000ms`）、新增 `application-api.yml`（`mangashelf-api`：`max=16 / min-idle=4 / timeout=3000ms`）、扩展 `application-worker.yml`（`mangashelf-worker`：`max=8 / min-idle=2 / timeout=10000ms`，保持 `spring.flyway.enabled=false`）。
   - `application.yml` 暴露 `spring.threads.virtual.enabled`（`MANGASHELF_VIRTUAL_THREADS_ENABLED`，默认 `false`）及 `mangashelf.jobs.{resolve,process,index}-concurrency`（默认 `2 / 1 / 1`）；`JobConsumer` 为全部三条业务队列显式绑定对应并发配额。
   - `compose.yaml`（`api`、`worker`）与 `deploy/compose.multi.yaml`（`api-2`）全量透传上述环境变量，经 `docker compose config` 实测覆写生效。
2. **多实例定时任务三态分布式互斥**：
   - `SharedCacheHelper` 新增 `LockStatus`（`ACQUIRED` / `HELD_BY_OTHER` / `DEGRADED`）与 `tryLockWithStatus(key, ttl)`：正常锁竞争（`HELD_BY_OTHER`）不计失败，Redis 不可用/异常/空响应（`DEGRADED`）计入 `mangashelf.redis.failures` 并安全降级；既有 `tryLock` 100% 向后兼容。
   - `ScheduledSyncService`（目录/Bangumi 周期同步）与 `BilibiliReaderService.scheduledPrune()` 接入三态互斥 + Lua CAS 解锁；`BilibiliReaderService` 同步将内部维护锁升级为 `ReentrantLock`（`tryLock()` 先占本地再取 Redis 租约，配置 40s 软截止严格小于 50s 租约，并对并发删除的 `NoSuchFileException` 容错跳过）。
3. **CI 门禁补齐**：`.github/workflows/ci.yml` 的 `backend-reliability-it` 纳管全部 6 项真实容器集成测试（`OutboxReliabilityIT`、`WorkerLeaseFencingIT`、`DomainEventOutboxIT`、`HotspotCacheBroadcastIT`、`WorkerMixedWorkloadIsolationIT`、`VirtualThreadsComparisonIT`）。

---

## 2. 独立二审与闭环记录

- 编码实现：委派 Codex（`gpt-6.2-sol`，`reasoningEffort=medium`）完成初版实现并通过 180 项测试。
- 独立二审：委派 Codex（`gpt-6.2-astra`，`reasoningEffort=high`）执行只读评审，识别 2 项 Major（共享缓存清理租约越界与 `NoSuchFileException` 并发删文件风险；混合负载实验缺空载基线且需界定共享 Outbox FIFO 边界）与 5 项 Minor（Compose 环境变量透传、虚拟线程实验分离成功吞吐/延迟与拒绝率、统一三组注入节奏与去脆性断言、连接池覆写边界用例、`tryLockWithStatus` 降级分支补计 `mangashelf.redis.failures`），已全部修复并复测闭环。

---

## 3. 两项真实对照实验实测数据

### 3.1 实验一：Worker 混合负载队列隔离（`WorkerMixedWorkloadIsolationIT`）

- **环境与负载**：真实 PostgreSQL 18 + RabbitMQ 4，`resolve/process/index = 2/1/1`，`prefetch = 1`；批处理制造 6 个 `content.process` + 3 个 `content.index`（各 500 ms），交互侧投递 4 个 `content.resolve`（各 40 ms）；以「任务创建到 DB 标记 `SUCCEEDED`」为统一计时口径。

| 场景 / 队列 | 样本数 | min | p50 | p95 | max | 说明 |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| 空载基线 `idle resolve` | 4 | `50.76 ms` | `54.18 ms` | `99.43 ms` | `99.43 ms` | 无批处理积压 |
| 混合负载 `mixed resolve` | 4 | `49.02 ms` | **`57.16 ms`** | **`103.66 ms`** | `103.66 ms` | 批处理积压期间仅增 `+2.98 ms`（p50） |
| 批处理 `process + index` | 9 | `516.05 ms` | `1541.20 ms` | `3081.81 ms` | `3081.81 ms` | 最后一个 `resolve` 比 `process`/`index` 分别早 `2952.33 ms` / `1418.54 ms` 完成 |

- **结论边界**：实测证明 RabbitMQ 三队列独立消费配额完全消除了消费端队头阻塞；共享 `outbox_events` 仍按单批 50 条 FIFO 派发，详见 [ADR-002](../adr/ADR-002-role-pools-and-virtual-threads.md)。

### 3.2 实验二：Java 25 虚拟线程三组对照（`VirtualThreadsComparisonIT`）

- **环境与负载**：OpenJDK 25 + 真实嵌入式 Tomcat + 真实 PostgreSQL 18（HikariCP `max=8`）+ 60 ms 慢上游本地并发桩；64 客户端并发（128 次慢请求 + 64 次穿插本地 DB `SELECT 1`），三组统一采用 `ready = 8` 注入触发。

| 实验组 | 配置 | 慢请求 ok RPS / 拒绝率 | 慢请求 ok p50 / p95 | 本地 DB 读 ok p50 / p95 | 上游峰值并发 | Hikari active / pending 峰值 |
| --- | --- | --- | --- | --- | ---: | --- |
| A | 平台线程（Tomcat `max=16`），无限流 | `247.66 req/s` / `0.00%` | `125.46` / `188.89 ms` | `127.68` / **`187.46 ms`** | `16` | `8` / `7` |
| B | 虚拟线程，无限流 | `610.11 req/s` / `0.00%` | `64.27` / `68.17 ms` | `3.05` / **`6.28 ms`** | **`48`** | `7` / `2` |
| C | 虚拟线程 + `ProviderResilienceGuard`（配额 8） | `126.82 req/s` / `0.00%` | `189.03` / `371.01 ms` | `3.10` / **`5.14 ms`** | **`8`** | `6` / **`0`** |

- **结论**：虚拟线程将受慢上游拖累的本地 DB 读 p95 压低约 **36 倍**（`187.46 ms → 5.14 ms`），但必须与 `ProviderResilienceGuard` 上游配额及有界 HikariCP 连接池搭配，才能将上游峰值并发控制在配额内（`48 → 8`）并消除连接池等待（`7 → 0`）。选型决策已沉淀至 [ADR-002](../adr/ADR-002-role-pools-and-virtual-threads.md)。

---

## 4. 全量自动化验证结果

```bash
JAVA_HOME="/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home" \
  server/mvnw -f server/pom.xml -B test
```

- **结果**：`Tests run: 181, Failures: 0, Errors: 0, Skipped: 0`（总耗时 `01:34 min`，退出码 `0`）。
- **新增/增强验证套件**：
  - `RolePoolConfigurationTest`（4/4，含单调低 `MANGASHELF_API_DB_POOL_MAX=2` 触发 HikariCP `validate()` 边界校验）
  - `SharedCacheHelperTest`（5/5，验证三态锁与 `mangashelf.redis.failures` 精准计数）
  - `ScheduledSyncServiceTest`（6/6，覆盖 `ACQUIRED` / `HELD_BY_OTHER` / `DEGRADED`）
  - `BilibiliReaderServiceTest`（8/8，覆盖 `scheduledPrune` 三态锁与 CAS 解锁）
  - `WorkerMixedWorkloadIsolationIT`（1/1）、`VirtualThreadsComparisonIT`（1/1）、`ArchitectureRulesTest`（7/7 零例外）。
- **Compose 校验**：`MANGASHELF_API_DB_POOL_MAX=20 MANGASHELF_WORKER_DB_POOL_MAX=6 MANGASHELF_VIRTUAL_THREADS_ENABLED=true MANGASHELF_JOBS_PROCESS_CONCURRENCY=2 docker compose -f compose.yaml -f deploy/compose.multi.yaml --profile full --profile multi config` 验证覆写生效。
