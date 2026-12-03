## Context

遵循 `AGENTS.md`（精简、按需拆分、不过度设计）与 `BACKEND_MIGRATION.md` §4（Provider 超时预算、并发配额、有限重试、故障隔离与本地桩故障测试），Wave 2-B 在不引入与 Spring Boot 4.1.2 / Java 25 存在兼容风险的重型 AOP 代理框架的前提下，提供直接可测、确定性时钟驱动的韧性网关与标准 W3C Trace Context 透传。

## Goals / Non-Goals

**Goals:**
- 按 `provider` 名称隔离并发配额（Bulkhead）与断路器状态机（`CLOSED`/`OPEN`/`HALF_OPEN`），慢源或故障源不拖累健康源与站内本地内容。
- 所有受保护外部调用自动产出 Prometheus Counter / Timer / Circuit Gauge。
- HTTP 请求支持标准 W3C `traceparent` 解析、生成与透传至 `DomainEventMessage` 及 `SearchDocumentEventConsumer` 日志 MDC。
- 本地桩故障测试覆盖断路三态、慢源并发隔离、超时取消、回滚开关与 Trace 透传。

**Non-Goals:**
- 本轮不部署独立的 OpenTelemetry Collector / Jaeger 容器，但输出的 `traceparent`（W3C Trace Context 规范）与 MDC `trace_id` 可无缝对接未来 OTel Agent 或 Grafana Tempo。
- 不对既有 `MangaDiscoveryService` 内置的每源熔断做重复叠加（避免双重熔断冲突）。

## Decisions

### D1：自研轻量 `ProviderResilienceGuard`（归属 `config` 模块）
- 零外部依赖、零反射/AOP 魔法、显式方法调用（`guard.execute(provider, operation, supplier)`），完美适配 Java 25 虚拟线程与 Spring Boot 4.1.2。
- 关键默认阈值可通过 `application.yml`（`mangashelf.resilience.*`）配置：
  - `enabled: true`
  - `max-concurrency-per-provider: 6`
  - `failure-threshold: 4`
  - `open-duration-seconds: 30`
  - `acquire-timeout-ms: 1500`
- 使用 `java.time.Clock` 构造，单元测试可直接注入可控时钟零等待验证 `OPEN -> HALF_OPEN -> CLOSED`。

### D2：标准 W3C `traceparent` 与异步事件透传
- `config.TraceContext` 严格校验 `^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$` 且拒绝全零 `traceId`/`spanId`，避免恶意畸形头污染日志。
- `DomainEventMessage` 新增末尾可选字段 `String traceId`，保留原 8 参数构造器重载，完全兼容既有 JSON 与测试。
- `SearchDocumentEventConsumer` 消费消息时在 `try/finally` 内绑定并清理 `trace_id` MDC，绝不污染消费线程。

## Risks / Trade-offs

- [部分历史测试以无 Spring 容器方式直接 `new BangumiService(...)` / `new BilibiliHttpClient(...)` / `new SeoRenderService(...)`] → `ProviderResilienceGuard` 在包级测试构造器中允许为 `null`（等价于直通执行），保证全部既有 142 项测试零改动兼容。

## 实测与落地记录（2026-12-02）

- **源标签精细隔离**：`BangumiService` 内部按实际目标域拆分 `bangumi`、`anilist`、`maccms` 三个独立 provider 隔离域（反查资源站走 `maccms`，防止资源站波动误伤 Bangumi 断路器）。
- **全量验证**：`server/mvnw -f server/pom.xml -B clean test` **148/148 通过**（耗时 `56.789 s`），含 `ProviderResilienceGuardTest`（3/3）、`TraceContextTest`（3/3）、`DomainEventOutboxIT`（4/4，含 `trace_id` 跨 RabbitMQ 透传断言）与 7 条零例外 ArchUnit 门禁。详见证验报告 `docs/validation/provider-resilience-guard-and-trace-context.md`。
