## 1. 服务端直方图与活跃 HTTP 客户端指标

- [x] 1.1 在 `server/src/main/resources/application.yml` 为 5 个核心延迟 Timer 开启有界 Prometheus 直方图分桶
- [x] 1.2 在 `ExternalHttpClients.java` 通过可选 `ObjectProvider<MeterRegistry>` 注册 `mangashelf.http.clients.active` Gauge（保持无参构造器兼容单测）

## 2. Prometheus 告警规则与 Grafana 自动 Provisioning

- [x] 2.1 升级 `deploy/observability/grafana-dashboard.json` 至 4 行 12 面板（覆盖流量/检索、外部源韧性与 HTTP 客户端、分角色 HikariCP 池/缓存广播/Redis/预签名、Outbox/任务/追更通知，并注明 Worker 抓取前提）
- [x] 2.2 新增 `deploy/observability/alerts.yml`（6 条核心告警规则）并更新 `deploy/observability/prometheus.yml`
- [x] 2.3 新增 `deploy/observability/provisioning/datasources/prometheus.yml` 与 `dashboards/dashboards.yml`，更新 `compose.yaml` 挂载配置

## 3. 契约测试、独立二审与归档

- [x] 3.1 新增 `ObservabilityContractTest` 核验 `ExternalHttpClients` 指标、全部 `mangashelf_*` PromQL 名称与 `PrometheusMeterRegistry` 精确一致及 Grafana 数据源 UID 一致性
- [x] 3.2 跑通 Java 25 全量单测（含 ArchUnit 10/10）、配置语法校验与 Codex 独立只读二审，修复全部问题，产出 `docs/validation/upgrade-observability-dashboard-for-wave4.md` 并归档提交
