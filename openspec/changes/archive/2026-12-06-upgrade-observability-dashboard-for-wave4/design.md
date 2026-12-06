# Design: 升级 Prometheus / Grafana 可观测看板与告警规则对齐 Wave 4

## 1. 真实指标清单（均核自服务端源码）

| Micrometer 名称 | Prometheus 导出名 | 标签 | 采集来源（角色） |
| --- | --- | --- | --- |
| `http.server.requests` | `http_server_requests_seconds_{count,sum,bucket}` | `uri`, `status` | API |
| `mangashelf.search.requests.total` | `mangashelf_search_requests_total` | `mode`, `strategy` | API |
| `mangashelf.search.duration` | `mangashelf_search_duration_seconds_{count,sum,bucket}` | `mode`, `strategy` | API |
| `mangashelf.search.embed.duration` | `mangashelf_search_embed_duration_seconds_{count,sum}` | `phase` | API / Worker |
| `mangashelf.provider.circuit.state` | `mangashelf_provider_circuit_state` | `provider`（0=CLOSED,1=OPEN,2=HALF_OPEN） | 按执行进程采集（API 含在线调用及管理员触发的 `sync:*`；Worker 定时同步需抓取 `mangashelf-worker`） |
| `mangashelf.provider.calls.total` | `mangashelf_provider_calls_total` | `provider`, `operation`, `outcome` | 按执行进程采集（同上） |
| `mangashelf.provider.call.duration` | `mangashelf_provider_call_duration_seconds_{count,sum,bucket}` | `provider`, `operation` | 按执行进程采集（同上） |
| `mangashelf.http.clients.active`（新增） | `mangashelf_http_clients_active` | 无 | API / Worker |
| `hikaricp.connections.{active,pending,max}` | `hikaricp_connections_{active,pending,max}` | `pool`（`mangashelf-api` / `mangashelf-worker`） | API / Worker |
| `mangashelf.hotspot.cache.requests` | `mangashelf_hotspot_cache_requests_total` | `name`, `result` | API |
| `mangashelf.hotspot.cache.broadcast` | `mangashelf_hotspot_cache_broadcast_total` | `direction`, `result` | API / Worker |
| `mangashelf.redis.failures` | `mangashelf_redis_failures_total` | 无 | API / Worker |
| `mangashelf.media.presign.requests` | `mangashelf_media_presign_requests_total` | `profile`, `result` | API |
| `mangashelf.outbox.pending` | `mangashelf_outbox_pending` | 无 | 双角色共享（API 即可采集） |
| `mangashelf.outbox.oldest_pending_seconds` | `mangashelf_outbox_oldest_pending_seconds` | 无 | 双角色共享（API 即可采集） |
| `mangashelf.outbox.dispatch.total` | `mangashelf_outbox_dispatch_total` | `result` | 双角色共享 |
| `mangashelf.outbox.confirm.duration` | `mangashelf_outbox_confirm_duration_seconds_{count,sum,bucket}` | 无 | 双角色共享 |
| `mangashelf.jobs.total` | `mangashelf_jobs_total` | `kind`, `outcome` | Worker（需抓取端） |
| `mangashelf.jobs.duration` | `mangashelf_jobs_duration_seconds_{count,sum,bucket}` | `kind`, `outcome` | Worker（需抓取端） |
| `mangashelf.jobs.lease.recovered` | `mangashelf_jobs_lease_recovered_total` | 无 | 双角色共享 |
| `mangashelf.jobs.lease.stale_rejected` | `mangashelf_jobs_lease_stale_rejected_total` | 无 | Worker（需抓取端） |
| `mangashelf.jobs.dlq.routed` | `mangashelf_jobs_dlq_routed_total` | 无 | Worker（需抓取端） |
| `mangashelf.notifications.fanout.total` | `mangashelf_notifications_fanout_total` | `event_type`, `result` | Worker（需抓取端） |

> **Worker 抓取前提（如实说明）**：`MangaShelfApplication` 将 `worker` 角色配置为 `WebApplicationType.NONE`（无 Web 容器与 HTTP 端口）。默认 `prometheus.yml` 仅抓取 `api:8080/actuator/prometheus`，因此在纯默认双容器模式下，API 侧指标（流量、检索、API 进程内的在线及管理员触发 `sync:*` 外部源韧性、`mangashelf-api` 连接池、热点缓存/广播、Redis 降级、媒体预签名、Outbox 积压快照与共享恢复）立即可见；仅在 Worker 进程递增的指标（`mangashelf_jobs_total`、`mangashelf_jobs_dlq_routed_total`、`mangashelf_notifications_fanout_total`、`mangashelf-worker` 连接池以及 Worker 定时同步产生的 `sync:*` 调用）需在后续为 Worker 启用 `job_name: mangashelf-worker` 抓取端后出数，看板面板说明与验证文档须显式注明，不伪造能力。

## 2. 服务端轻量增强

1. `server/src/main/resources/application.yml`：在 `management.metrics.distribution` 下为 `http.server.requests`、`mangashelf.provider.call.duration`、`mangashelf.search.duration`、`mangashelf.outbox.confirm.duration`、`mangashelf.jobs.duration` 开启 `percentiles-histogram: true`，同时设置合理 `minimum-expected-value` / `maximum-expected-value`（如 `5ms`..`30s`）避免直方图基数失控。
2. `ExternalHttpClients.java`：保留无参构造器供单测直接 `new ExternalHttpClients()`；将 `@Autowired` 构造器改为接收 `ObjectProvider<MeterRegistry>`，若可用则注册 `Gauge.builder("mangashelf.http.clients.active", this, ExternalHttpClients::activeClientCount)`（注意遵循 `config` 模块零业务依赖规则，不违反 ArchUnit 10/10）。

## 3. 可观测配置与开箱即用 Provisioning

1. `deploy/observability/grafana-dashboard.json`（保留原路径兼容既有文档链接，UID 保持 `mangashelf-overview`，`schemaVersion: 39`）：
   - 组织为 4 行 12 个清晰面板（Row 1: API & Search；Row 2: External Provider Resilience & HTTP Clients；Row 3: DB Pools, Cache & Media Presign；Row 4: Outbox, Worker Jobs & Catch-up Notifications）；
   - 所有目标均绑定明确数据源 `{ "type": "prometheus", "uid": "prometheus" }`（与自动 provisioning 的 Prometheus 数据源 UID 严格一致！）；
   - 断路器状态面板使用 `valueMappings`（`0=CLOSED`、`1=OPEN`、`2=HALF_OPEN`）与清晰色阶阈值。
2. `deploy/observability/alerts.yml`：定义 6 条低噪告警规则（`MangaShelfProviderCircuitOpen`、`MangaShelfOutboxBacklog`、`MangaShelfHikariPendingConnections`、`MangaShelfCacheBroadcastErrors`、`MangaShelfRedisFailures`、`MangaShelfJobDlqRouted`）。
3. `deploy/observability/prometheus.yml`：接入 `rule_files: ["/etc/prometheus/alerts.yml"]`，保持 `api:8080` 抓取目标并注释说明多实例 `api-2:8080` 与 Worker 无 Web 容器边界。
4. `deploy/observability/provisioning/datasources/prometheus.yml`（`uid: prometheus`, `url: http://prometheus:9090`, `isDefault: true`）与 `deploy/observability/provisioning/dashboards/dashboards.yml`（指向 `/var/lib/grafana/dashboards`）。
5. `compose.yaml`：`prometheus` 额外只读挂载 `alerts.yml`；`grafana` 只读挂载 `provisioning/` 与 `grafana-dashboard.json` 到 `/var/lib/grafana/dashboards/mangashelf-overview.json`。

## 4. 验证策略

1. 新增单元测试 `ObservabilityContractTest`（非容器快测，CI 直接执行）：
   - 验证 `ExternalHttpClients` 注册并实时更新 `mangashelf.http.clients.active`；
   - 使用真实 `PrometheusMeterRegistry` 模拟注册全套业务指标，解析 `deploy/observability/grafana-dashboard.json` 与 `deploy/observability/alerts.yml` 中所有 `mangashelf_*` 指标名，断言 **100% 匹配真实导出名**（防 PromQL 与 Java 指标名漂移），并断言所有 panel `id` 唯一、数据源 UID 与 `provisioning/datasources/prometheus.yml` 一致；
2. 用 `docker compose --profile full --profile obs config` 与 Prometheus `promtool check config` / `promtool test rules` 校验配置合法性与告警边界行为；
3. 跑通 Java 25 后端测试（含 ArchUnit 10/10）与 `openspec validate --all --strict`，并委派 Codex（`gpt-6.2-astra` / `high`）独立只读二审。

## 5. 2026-12-06 两轮 Codex 独立只读二审与实测结果

- **第一轮 Codex（`gpt-6.2-astra` / `high`）二审（2 Major + 5 Minor + 1 Nit）**：
  - 将 `JobMetrics` 两个 Outbox Gauge 移出 Prometheus `scrape()` 线程，改为 `@Scheduled` 后台刷新内存快照，彻底消除 HikariCP 连接池耗尽时 `scrape()` 阻塞超时（原实测 6.022s > 5s 超时）导致告警盲区的隐患；
  - `MangaShelfProviderCircuitOpen` 补充最低有效样本数与在线条件，Worker 专属面板与 DLQ 告警按 `job="mangashelf-worker"` 过滤，补齐 `specs/observability/spec.md` 规格增量，并将 `--profile full,obs` 全部修正为 `--profile full --profile obs`。
- **第二轮 Codex（`gpt-6.2-astra` / `high`）复核（1 Major + 3 Minor）**：
  - 将 `count_over_time` 由子查询 `[5m:5s]` 改为原始范围向量 `[5m]`（彻底防范无显式 `stale` 缺样时子查询沿用旧值误报）；
  - 三条计数告警（DLQ / 广播 / Redis）由 `increase()` 改为无外推的实际观测增量三分支公式（精确支持窗口起点存在、稀疏新序列与重启归零）；
  - `ObservabilityContractTest` 改用真实 Spring MVC `ServerHttpObservationFilter` + `MockMvc` 与真实 HikariCP `MicrometerMetricsTrackerFactory`，按子表达式输入指标严格核对标签（`le` 仅限 `*_bucket`）并校验 5 组首末有限直方图桶；
  - 对齐面板 5 与设计正文对进程汇总口径的描述。
- **实测结果**：
  - `server/mvnw -B test`（Java 25.0.5 + PG 18 + RabbitMQ 4）：**221/221 通过**（0 失败、0 错误、0 跳过，耗时 `01:33 min`），含 ArchUnit **10/10** 与 `ObservabilityContractTest` **3/3**；
  - Prometheus v3.2.1 `promtool check config` + **8 组 `promtool test rules`**（覆盖缺样 `_x60`、显式 `stale`、稀疏两点、整数边界与重启归零）全部通过；
  - `docker compose --profile full --profile obs config --services`（9 服务）与 `openspec validate --all --strict` 全部通过。
