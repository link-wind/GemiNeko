# Proposal: 升级 Prometheus / Grafana 可观测看板与告警规则对齐 Wave 4

## Why

现有 `deploy/observability/grafana-dashboard.json` 仍停留在 2026-11-25（仅 6 个早期面板），且存在三处可观测盲区：
1. `server/src/main/resources/application.yml` 未开启 `http.server.requests`、`mangashelf.provider.call.duration`、`mangashelf.search.duration` 的 Prometheus 直方图分桶，导致既有 p95 延迟面板在真实环境下无 `*_bucket` 数据；
2. Wave 2–4 新增的外部源熔断/限流（`ProviderResilienceGuard`）、活跃 `HttpClient` 实例数（`ExternalHttpClients`）、L1 热点缓存跨实例广播（`mangashelf.hotspot.cache.broadcast`）、分角色 HikariCP 连接池水位（按 `pool` 区分 `mangashelf-api` 与 `mangashelf-worker`）、Redis 降级计数、媒体预签名复用与追更通知扇出均未纳入看板与告警规则；
3. `compose.yaml` 中的 `grafana` 未配置 Datasource 与 Dashboard 自动 provisioning，执行 `docker compose --profile full --profile obs up -d` 后无法开箱即用。

## What Changes

1. 在 `server/src/main/resources/application.yml` 为关键延迟 Timer 开启有界 Prometheus 直方图分桶（`http.server.requests`、`mangashelf.provider.call.duration`、`mangashelf.search.duration`、`mangashelf.outbox.confirm.duration`、`mangashelf.jobs.duration`）；
2. 在 `ExternalHttpClients` 注册可选 `MeterRegistry` Gauge `mangashelf.http.clients.active`，如实暴露当前活跃共享 HTTP 客户端数（保持零参数构造器兼容测试）；
3. 升级 `deploy/observability/grafana-dashboard.json` 为 4 分区 12 面板（覆盖流量/检索、外部源韧性与 HTTP 客户端、分角色连接池与缓存/预签名、Outbox/异步任务/追更通知，并如实注明 Worker `WebApplicationType.NONE` 抓取前提）；
4. 新增 `deploy/observability/alerts.yml`（Prometheus 基础告警规则）与 `deploy/observability/provisioning/{datasources,dashboards}/`（Grafana 自动加载配置），更新 `deploy/observability/prometheus.yml` 与 `compose.yaml`（挂载告警与 provisioning 卷）；
5. 新增自动化契约测试核验 `grafana-dashboard.json` 与 `alerts.yml` 中全部 `mangashelf_*` PromQL 指标名与真实 `PrometheusMeterRegistry` 输出精确对齐，以及 JSON/YAML 语法合法性。

## Impact

- 后端仅增加 1 个只读 Gauge 与 `application.yml` 直方图分桶配置，不改变任何 API 契约、数据库表结构或 Worker `WebApplicationType.NONE` 运行形态；
- 保持 ArchUnit 10/10 零例外全绿与既有 218+ 后端测试零回归。
