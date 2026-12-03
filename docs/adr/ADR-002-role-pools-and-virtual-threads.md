# ADR-002：按运行角色预算数据库连接池与 Java 25 虚拟线程准入策略

- 日期：2026-12-03
- 状态：已采纳（Wave 3-A 起生效）
- 依据：`docs/DESIGN.md` 第 6/20 节、`docs/BACKEND_AUDIT.md` §5 & §6、`docs/validation/configure-role-pools-and-workload-experiments.md`

## 背景

MangaShelf 采用单一 Java 工程、两种运行角色（`api` / `worker`）部署，并支持通过 `deploy/compose.multi.yaml` 扩展多 API 副本。此前 API 与 Worker 均沿用 HikariCP 默认 10 连接，未区分交互式短事务与后台批处理连接预算；同时在升级至 OpenJDK 25 / Spring Boot 4.1.2 后，需要以真实压测数据而非猜测决定是否默认启用 `spring.threads.virtual.enabled` 以及虚拟线程下的上游/数据库保护边界。

## 备选方案

1. **继续沿用默认 10 连接与平台线程**：多副本扩缩容时难以显式核算总连接数；在模拟慢上游并发压测中，Tomcat 平台线程池被慢上游占满后导致站内本地 DB 读 p95 飙升至 `187.46 ms`。
2. **直接无保护开启 `spring.threads.virtual.enabled=true`**：虽可将本地 DB 读 p95 压低至 `6.28 ms`，但实测显示无上游限流时虚拟线程会将对外部站点的瞬时并发放大至 `48`（突破原 16 线程上限），容易击穿上游限流或反向打满数据库连接池。
3. **分角色显式 HikariCP 连接池预算 + 虚拟线程保留可配置开关且强制配对上游 Bulkhead 与有界连接池**（采纳）：
   - 通过 Spring profile 配置文件显式隔离 `api`（默认 `max=16, min-idle=4, timeout=3000ms`）与 `worker`（默认 `max=8, min-idle=2, timeout=10000ms`）数据库连接预算，并通过 `compose.yaml` / `deploy/compose.multi.yaml` 全量透传环境变量；
   - `spring.threads.virtual.enabled` 默认保守保持 `false`（`MANGASHELF_VIRTUAL_THREADS_ENABLED=false`），提供一键开启能力；当线上出现大量慢外源 I/O 且已启用 `ProviderResilienceGuard`（默认开启）与明确 DB 连接池上限时，可直接通过环境变量开启虚拟线程而不会放大上游与 DB 冲击。

## 实测证据（2026-12-03）

在 Java 25 + 真实嵌入式 Tomcat + PostgreSQL 18（HikariCP `max=8`）+ 60ms 本地慢上游桩（64 客户端并发、128 次慢请求 + 64 次穿插本地 DB 读、统一 `ready=8` 注入触发）下实测：

| 实验组 | 线程模型 / 限流配置 | 慢请求成功吞吐 / 拒绝率 | 慢请求 ok p95 | 本地 DB 读 ok p95 | 上游峰值并发 | Hikari 等待峰值 |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| A | 平台线程（Tomcat max=16），无限流 | `247.66 req/s` / `0.00%` | `188.89 ms` | **`187.46 ms`** | `16` | `7` |
| B | 虚拟线程，无限流 | `610.11 req/s` / `0.00%` | `68.17 ms` | **`6.28 ms`** | **`48`** | `2` |
| C | 虚拟线程 + `ProviderResilienceGuard`（配额 8） | `126.82 req/s` / `0.00%` | `371.01 ms` | **`5.14 ms`** | **`8`** | **`0`** |

结论：虚拟线程能将受慢上游拖累的本地 DB 读延迟降低 **36 倍**（`187.46 ms → 5.14 ms`），但**必须**配合 `ProviderResilienceGuard` 上游配额（将上游峰值从 `48` 钳制回 `8`）与有界 HikariCP 连接池（等待峰值降至 `0`）。

## 决策

1. 固定角色默认连接池预算：`default=12`、`api=16`（快速失败 3s）、`worker=8`（容忍 10s，匹配 `resolve=2 / process=1 / index=1` 默认队列配额）。多副本部署总连接核算公式：`api_replicas × MANGASHELF_API_DB_POOL_MAX + worker_replicas × MANGASHELF_WORKER_DB_POOL_MAX + 运维预留 < PG max_connections`。
2. 保持 `MANGASHELF_VIRTUAL_THREADS_ENABLED=false` 为默认保守值，所有支持虚拟线程的组件不得依赖 `synchronized` 包裹长阻塞 I/O（已同步将 `BilibiliReaderService` 维护锁迁移至 `ReentrantLock`）；开启虚拟线程的前提是同时保持 `MANGASHELF_RESILIENCE_ENABLED=true` 与显式 HikariCP 上限。
3. 明确 Worker 队列隔离边界：`content.resolve` / `content.process` / `content.index` 独立消费者并发配额可消除 RabbitMQ 消费端队头阻塞（空载 `p50=54.18 ms` vs 批处理积压 `3081.81 ms` 期间 `p50=57.16 ms`），但共享 `outbox_events` 仍按单批 50 条 FIFO 派发；若未来单次写入超过一个 Outbox 派发批次且交互任务出现派发排队，再单独评估按优先级拆 `outbox_events` 扫描。

## 重新评估条件

- 当线上 API 实例观测到因外部源慢响应导致 Tomcat 线程活跃率持续 > 70%，且全仓已核查无 `synchronized` 固定载体线程热点时，可将 `MANGASHELF_VIRTUAL_THREADS_ENABLED` 调整为默认 `true`。
- 当 API/Worker 副本数扩展导致总连接数逼近 PostgreSQL `max_connections` 的 70% 时，优先下调单实例配额或引入 PgBouncer。
