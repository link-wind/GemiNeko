# Wave 2-B 验证报告：外部源统一韧性保护与 W3C Trace Context 透传

> 变更：`provider-resilience-guard-and-trace-context`
> 日期：2026-12-02
> 环境：macOS / OpenJDK 25.0.5.0.3 / Spring Boot 4.1.2 / PostgreSQL 18 / RabbitMQ 4 / ArchUnit 1.4.2
> 范围：零 Flyway DDL 变更、零破坏外部 HTTP API，新增按源隔离的韧性网关与标准 W3C `traceparent` 同步/异步全链路透传。

---

## 1. 交付能力清单

1. **按外部源隔离的轻量韧性网关（`config.ProviderResilienceGuard`）**：
   - 每个外部源（`bangumi`、`anilist`、`maccms`、`bilibili`、`indexnow`）拥有独立 Bulkhead 并发配额（默认 6 并发 / 获取超时 1500ms）与三态断路器（`CLOSED` → 连续 4 次 5xx/IO 失败 → `OPEN` 冷却 30s → `HALF_OPEN` 单探针恢复）。
   - 4xx 业务异常不触发断路，仅上游 5xx / IO / 超时计入故障；断路打开或配额耗尽快速抛出 `ProviderUnavailableException`（HTTP 503 `PROVIDER_UNAVAILABLE`）。
   - 自动注册 Prometheus 指标：`mangashelf.provider.calls.total`（`provider`/`operation`/`outcome`）、`mangashelf.provider.call.duration`、`mangashelf.provider.circuit.state`。
   - 已接入 `BangumiService`、`BilibiliHttpClient`（同时补齐 `@PreDestroy` 关闭自建 `HttpClient`）与 `SeoRenderService`。
2. **标准 W3C Trace Context（`traceparent`）端到端透传**：
   - 新增 `config.TraceContext`，校验标准 `00-<32hex>-<16hex>-<2hex>` 格式并拒绝全零 ID；
   - `RequestObservabilityFilter` 解析或生成 `traceparent`，注入 `trace_id` / `span_id` 至 SLF4J MDC 并回写响应头 `traceparent`，`application.yml` 控制台日志模板升级为 `[%X{trace_id:-}] [%X{request_id:-}] [%X{user_id:-}]`；
   - `DomainEventMessage` 新增向后兼容的 `traceId` 字段，`DomainEventPublisher` 自动采集当前 `trace_id`，`SearchDocumentEventConsumer` 消费时自动绑定至 MDC 并在 `finally` 还原清理。

---

## 2. 自动化验证结果

```bash
JAVA_HOME="/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home" \
  server/mvnw -f server/pom.xml -B clean test
```

- **结果**：`Tests run: 148, Failures: 0, Errors: 0, Skipped: 0`（总耗时 `56.789 s`，退出码 `0`）。
- **新增用例**：
  - `com.mangashelf.config.ProviderResilienceGuardTest`（3/3 通过）：
    1. `circuitOpensAfterConsecutiveFailuresAndRecoversViaHalfOpenProbe`：使用确定性 `Clock` 验证 `CLOSED → OPEN` 快失败（含 `circuit_open` 指标计数）→ `HALF_OPEN` 探测 → `CLOSED`。
    2. `slowProviderBulkheadSaturationNeverBlocksHealthyProvider`：本地阻塞桩占满 `slow-source` 配额触发 `BULKHEAD_REJECTED`，同时 `healthy-source` 在毫秒级正常通过，验证慢源不拖累健康源。
    3. `client4xxErrorsDoNotTripCircuitAndDisabledSwitchBypassesGuard`：验证 4xx 不误触发断路及 `enabled=false` 回滚旁路开关生效。
  - `com.mangashelf.config.TraceContextTest`（3/3 通过）：验证合法上游 `traceparent` 沿用 `trace_id` 派生子 `span_id`、全零/畸形头拒绝并重签、`RequestObservabilityFilter` 完整写入并清理 MDC。
  - `com.mangashelf.ingestion.DomainEventOutboxIT`（4/4 通过）：新增真实 RabbitMQ 队列消息 `traceId` 透传断言。
- **架构门禁**：`ArchitectureRulesTest` 7/7 零例外通过。

---

## 3. 回滚与后续衔接

- **即时回滚开关**：设置 `MANGASHELF_RESILIENCE_ENABLED=false`（`mangashelf.resilience.enabled=false`）可立即旁路断路器与并发配额拦截，同时保留指标采集；本变更零数据库迁移，可随时 `git revert`。
- **Wave 2 总结**：至此 Backend V2.1 的 **Wave 0（源码审计）→ Wave 1（A/B/C 零例外架构门禁与巨类拆解）→ Wave 2（A/B 通用领域事件 Outbox + 搜索增量同步 + 外部源韧性与 W3C Trace 透传）** 全部完成并实测验收通过。
