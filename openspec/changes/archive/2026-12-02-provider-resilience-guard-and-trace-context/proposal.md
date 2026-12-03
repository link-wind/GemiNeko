## Why

在 Wave 2-A 完成通用领域事件 Outbox 与搜索增量同步后，按照 `BACKEND_MIGRATION.md` §4，后端仍缺两项平台韧性与可观测性护栏：
1. 外部源调用（Bangumi、AniList、Bilibili 漫画、IndexNow 等）各自手写超时与重试，缺乏统一的按源并发配额（Bulkhead）、断路器状态机（`CLOSED`/`OPEN`/`HALF_OPEN`）与 Prometheus 指标暴露，慢源或故障源容易拖垮同进程请求线程；
2. 请求日志虽有 `request_id` 与 `user_id`，但尚未支持标准 W3C `traceparent` 追踪上下文，也未将 `trace_id` 经 Outbox 与 RabbitMQ 透传至异步 Worker 消费者，跨同步/异步链路排障困难。

本变更作为 **Wave 2-B**，在零 Flyway DDL 与零外部 API 破坏的前提下，落地按源隔离的统一韧性网关与端到端 W3C 追踪上下文透传，并用本地故障桩验证慢源不拖累健康源。

## What Changes

1. **按源隔离的统一外部韧性网关（`config/ProviderResilienceGuard`）**：
   - 每个外部源独立维护并发信号量配额（Bulkhead）、连续失败断路器（`CLOSED` → `OPEN` → `HALF_OPEN`）与超时预算，快失败抛出显式 `ProviderUnavailableException`；
   - 暴露统一 Micrometer 指标：`mangashelf.provider.calls.total`（含 `provider`/`operation`/`outcome` 标签）、`mangashelf.provider.call.duration` 与 `mangashelf.provider.circuit.state`；
   - 提供即时回滚开关 `mangashelf.resilience.enabled`（默认 `true`），接入 `BangumiService`（`bangumi` / `anilist`）、`BilibiliHttpClient`（`bilibili`，并补齐 `@PreDestroy` 关闭 `HttpClient`）与 `SeoRenderService`（`indexnow`）。
2. **标准 W3C `traceparent` 跨同步/异步链路透传**：
   - 新增 `config/TraceContext`，支持解析上游合法 W3C `traceparent` 或生成新的 32-hex `trace_id` / 16-hex `span_id`；
   - `RequestObservabilityFilter` 写入 `trace_id` / `span_id` 到 SLF4J MDC 并回写响应头 `traceparent`，`application.yml` 日志格式加入 `%X{trace_id:-}`；
   - `DomainEventMessage` 增加可选 `traceId` 字段（向后兼容既有 JSON），`DomainEventPublisher` 自动采集当前 `trace_id`，`SearchDocumentEventConsumer` 消费时自动还原至 MDC，串联 HTTP → Outbox → RabbitMQ → Worker 全链路日志。
3. **本地桩故障隔离测试**：新增 `ProviderResilienceGuardTest` 与 `TraceContextTest`，使用本地阻塞/失败桩验证断路器三态转换、慢源占满自身配额时健康源仍低延迟放行、指标计数准确以及 `traceparent` 透传与清理。

## Capabilities

无数据库迁移与外部 API 破坏（`skip_specs: true`）；新增可选 `traceparent` 响应头，兼容所有现有客户端。

## Impact

- 零 Flyway 迁移，零第三方重量级框架冲突，100% 遵守 7 条零例外 ArchUnit 门禁。
- 回滚：通过 `mangashelf.resilience.enabled=false` 可一键停用断路与并发拦截，随时可 `git revert`。
