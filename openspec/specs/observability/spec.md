# observability Specification

## Purpose
TBD - created by archiving change upgrade-observability-dashboard-for-wave4. Update Purpose after archive.

## Requirements

### Requirement: 指标抓取无数据库阻塞与可观测契约对齐

应用暴露 `/actuator/prometheus` 指标抓取时，Outbox 积压与最老待派发事件年龄 Gauge MUST 读取后台定时刷新的内存快照，严禁在指标抓取线程中同步执行数据库查询，确保 HikariCP 连接池耗尽时 Prometheus 仍能在抓取超时内正常采集 `hikaricp_connections_pending` 并触发告警。`ExternalHttpClients` MUST 暴露 `mangashelf.http.clients.active` 活跃客户端数 Gauge；核心延迟 Timer（`http.server.requests`、`mangashelf.provider.call.duration`、`mangashelf.search.duration`、`mangashelf.outbox.confirm.duration`、`mangashelf.jobs.duration`）MUST 启用有界 Prometheus 直方图分桶（最小 5ms，最大 30s / 任务 10m）。

#### Scenario: 连接池耗尽时不拖慢 Prometheus 抓取
- **WHEN** `OutboxRepository` 因连接池耗尽阻塞或抛出超时异常，外部抓取 `/actuator/prometheus`
- **THEN** 指标抓取瞬时返回（不触发 DB 查询），保留最近一次有效 Outbox 快照，且 `hikaricp_connections_pending` 正常导出供告警规则求值

#### Scenario: 看板与告警指标名、标签与分桶边界与服务端一致
- **WHEN** 运行 `ObservabilityContractTest` 对照真实 `PrometheusMeterRegistry` 输出检查 `deploy/observability/grafana-dashboard.json` 与 `deploy/observability/alerts.yml`
- **THEN** 全部业务与框架指标名、选择器/分组标签键及 5 组直方图首末有限桶边界均 100% 匹配，且 Grafana 自动配置的数据源 UID 与看板一致

### Requirement: 角色精准过滤与低误报告警规则

Grafana 看板中仅由 Worker 进程维护的指标（任务执行结果/耗时、旧租约拒绝、死信队列、追更通知扇出）以及 `MangaShelfJobDlqRouted` 告警规则 MUST 按 `job="mangashelf-worker"` 过滤，避免默认仅抓取 API 时绘制误导性零线，同时如实注明按执行进程采集的范围（API 亦会触发部分 `sync:*` 调用）。外部源反复熔断告警 `MangaShelfProviderCircuitOpen` MUST 同时校验窗口内最低有效样本数与当前序列在线，防止短暂 OPEN 后目标掉线被旧样本误报；计数增量类告警 MUST 对 `increase()` 消除窗口外推误差，避免恰好达到整数阈值时提前触发。

#### Scenario: 断路器短暂熔断后掉线不误报
- **WHEN** 某外部源连续上报 6 个 5 秒 OPEN 样本后目标下线变为 stale
- **THEN** `MangaShelfProviderCircuitOpen` 规则因有效样本数不足且当前序列已掉线而不进入 `firing`

#### Scenario: 计数告警在整数边界不提前触发
- **WHEN** `mangashelf_jobs_dlq_routed_total{job="mangashelf-worker"}` 在 10 分钟窗口内恰好增加 3 次（阈值 `> 3`）
- **THEN** 规则不进入 `firing`；当实际增量达到 4 次并满足持续时间后准确进入 `firing`
