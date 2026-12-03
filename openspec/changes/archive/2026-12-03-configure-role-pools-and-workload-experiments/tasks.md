## 1. 按角色连接池预算与 Worker 队列配额

- [x] 1.1 在 `application.yml` 增加默认 HikariCP 参数、`spring.threads.virtual.enabled` 开关与 `mangashelf.jobs.{resolve,process,index}-concurrency` 配置；新增 `application-api.yml` 并扩展 `application-worker.yml` 实现 API/Worker 分角色连接池预算，并在 `compose.yaml` 与 `deploy/compose.multi.yaml` 全量透传环境变量
- [x] 1.2 在 `JobConsumer` 为 `content.process` 与 `content.index` 显式接入并发配额配置，并补充 `RolePoolConfigurationTest` 验证各 profile 预算及降低最大值覆写边界

## 2. 多实例定时任务分布式互斥

- [x] 2.1 在 `SharedCacheHelper` 新增 `LockStatus` / `LockAttempt` 与 `tryLockWithStatus`，精确区分 `ACQUIRED` / `HELD_BY_OTHER` / `DEGRADED` 并补全降级指标计数，保持 `tryLock` 向后兼容
- [x] 2.2 为 `ScheduledSyncService`（目录/Bangumi 周期同步）与 `BilibiliReaderService`（`@Scheduled` 缓存清理，升级 `ReentrantLock` + 40s 软截止 + `NoSuchFileException` 容错）接入分布式互斥与故障降级，并补充三态与 Lua CAS 解锁单测

## 3. 两项真实对照实验、ADR 与归档

- [x] 3.1 新增 `WorkerMixedWorkloadIsolationIT`（真实 PostgreSQL 18 + RabbitMQ 4），实测对比空载基线与大批量 `content.process`/`content.index` 积压下的交互式 `content.resolve` 延迟
- [x] 3.2 新增 `VirtualThreadsComparisonIT`（Java 25 + 真实嵌入式 Tomcat + HikariCP + 慢上游桩），完成统一注入节奏、分离成功吞吐/延迟与拒绝率的平台线程 / 虚拟线程无限流 / 虚拟线程+限流三组实测对照
- [x] 3.3 跑通全量后端测试（181/181，含 ArchUnit 7/7）与独立二审评审（`gpt-6.2-astra` / `high`），补齐 `.github/workflows/ci.yml` IT 白名单，撰写 `docs/adr/ADR-002-role-pools-and-virtual-threads.md` 与 `docs/validation/configure-role-pools-and-workload-experiments.md` 并归档变更
