# P1-1 验证记录：升级 Prometheus / Grafana 可观测看板与告警规则对齐 Wave 4

- **验证日期**：2026-12-06
- **关联 OpenSpec**：`upgrade-observability-dashboard-for-wave4`（含新增主规格 `specs/observability/spec.md`）
- **环境**：macOS / OpenJDK `25.0.5.0.3` / Spring Boot `4.1.2` / PostgreSQL 18 / RabbitMQ 4 / Prometheus `v3.2.1`

---

## 1. 验证命令与结果汇总

| 检查项 | 命令 | 实测结果 |
| --- | --- | --- |
| Java 25 全量后端测试（含容器 IT） | `DOCKER_CONFIG=<tmp> JAVA_HOME=<jdk25> server/mvnw -f server/pom.xml -B test` | **221 / 221 通过**（0 失败、0 错误、0 跳过，总耗时 `01:33 min`） |
| ArchUnit 架构门禁 | `ArchitectureRulesTest` | **10 / 10 通过**（零例外） |
| 可观测指标与标签/分桶契约测试 | `ObservabilityContractTest` | **3 / 3 通过**（`ExternalHttpClients` 活跃 Gauge、`JobMetrics` 零查库 `scrape()`、真实 MVC+Hikari+业务样本的全指标/子表达式标签/5 组首末有限桶边界） |
| Prometheus 配置与 8 组告警边界单测 | `prom/prometheus:v3.2.1` `promtool check config` + `promtool test rules` | **全部通过**（6 条告警规则合法；覆盖 6×5s OPEN 后缺样 `_x60` 与显式 `stale` 不误报、持续 OPEN 触发、HikariCP 等待触发、稀疏/满窗整数边界 DLQ 3/4 · 广播 5/6 · Redis 10/11、进程重启计数归零后触发） |
| Docker Compose 配置校验 | `docker compose --profile full --profile obs config --services` | **通过**（解析出全部 9 个服务：`api`、`db`、`grafana`、`prometheus`、`rabbitmq`、`redis`、`storage`、`web`、`worker`） |
| OpenSpec 严格校验与空白检查 | `openspec validate --all --strict --no-interactive` + `git diff --check` | **全部通过、0 空白告警** |

---

## 2. 核心加固与交付内容

1. **指标抓取与连接池耗尽解耦（`JobMetrics.java`）**：
   - 将 `mangashelf.outbox.pending` 与 `mangashelf.outbox.oldest_pending_seconds` 从同步 DB 回调改为后台 `@Scheduled` 定时刷新内存快照（默认 5 秒），连接池耗尽或 DB 超时时仅记警告并保留上次有效快照，彻底消除 Prometheus `scrape()` 被两个 3s 连接超时拖垮（> 5s 抓取超时）导致 `hikaricp_connections_pending` 告警失明的隐患。
2. **服务端有界直方图与活跃 HTTP 客户端指标（`application.yml` + `ExternalHttpClients.java`）**：
   - 为 `http.server.requests`、`mangashelf.provider.call.duration`、`mangashelf.search.duration`、`mangashelf.outbox.confirm.duration`（`5ms..30s`）及 `mangashelf.jobs.duration`（`5ms..10m`）启用有界 Prometheus 直方图；
   - `ExternalHttpClients` 新增可选 `MeterRegistry` 注入并注册 `mangashelf.http.clients.active` Gauge（创建/复用/关闭归零均已验证）。
3. **12 面板 Grafana 看板 + 自动 Provisioning + 6 条低噪告警**：
   - 升级 `deploy/observability/grafana-dashboard.json` 至 4 行 12 面板，按 `job="mangashelf-worker"` 隔离 Worker 专属查询（任务执行、旧租约拒绝、DLQ、追更通知扇出），明确注明按执行进程采集范围；
   - 新增 `deploy/observability/alerts.yml`（原始 `[5m]` 样本数 + 在线校验防缺样/掉线误报，三分支无外推增量公式消除 `increase()` 边界外推误触发）；
   - 新增 `deploy/observability/provisioning/{datasources,dashboards}/` 并在 `compose.yaml` 只读挂载至 Prometheus 与 Grafana，支持 `docker compose --profile full --profile obs up -d` 开箱即用。

---

## 3. 已知限制

- `worker` 角色按设计采用 `WebApplicationType.NONE`（无 Web 容器与 HTTP 端口），默认 `prometheus.yml` 仅抓取 `api:8080/actuator/prometheus`；按 `job="mangashelf-worker"` 过滤的 Worker 面板与 `MangaShelfJobDlqRouted` 告警需待后续为 Worker 开启抓取端并配置 `job_name: mangashelf-worker` 后出数。
- 本轮已通过 `promtool`、Compose 配置解析与 `ObservabilityContractTest` 完成全量自动化核验，尚未启动完整 Grafana 容器做浏览器人工截屏巡检。
