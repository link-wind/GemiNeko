## 1. 按源隔离的外部韧性网关与本地桩故障测试

- [x] 1.1 在 `config` 新增 `ProviderResilienceGuard` 与 `ProviderUnavailableException`，实现按源 Bulkhead 并发配额、三态断路器、Micrometer 指标及 `mangashelf.resilience.enabled` 回滚开关
- [x] 1.2 将 `BangumiService`（`bangumi` / `anilist` / `maccms`）、`BilibiliHttpClient`（`bilibili`，含 `@PreDestroy` 关闭 `HttpClient`）与 `SeoRenderService`（`indexnow`）接入 `ProviderResilienceGuard`
- [x] 1.3 新增 `ProviderResilienceGuardTest`，使用本地阻塞/故障桩验证断路三态、慢源不拖累健康源、指标统计与开关旁路

## 2. W3C Trace Context 与异步链路透传

- [x] 2.1 新增 `config.TraceContext`，升级 `RequestObservabilityFilter` 与 `application.yml` 日志模板支持 W3C `traceparent` 与 `trace_id`/`span_id` MDC
- [x] 2.2 在 `DomainEventMessage`、`DomainEventPublisher` 与 `SearchDocumentEventConsumer` 中透传与还原 `traceId`，新增 `TraceContextTest` 并在 `DomainEventOutboxIT` 验证跨 RabbitMQ `traceId` 透传

## 3. 全量验证与归档

- [x] 3.1 运行全量后端测试（含 7 条零例外 ArchUnit 门禁与全部容器集成测试）及 OpenSpec 校验，撰写 `docs/validation/provider-resilience-guard-and-trace-context.md` 并归档变更
