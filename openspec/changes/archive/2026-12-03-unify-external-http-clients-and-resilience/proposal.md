## Why

经过 Wave 1–3 后，后端逻辑边界与主要运行时治理已落地，但在外部源数据面仍存在两项明确的运行时隐患（`docs/BACKEND_AUDIT.md` §5）：
1. 全仓仍有 **17 处**散落的 `HttpClient.newBuilder()`，全部分布在 `external` 与 `external.manga` 中，各自维护连接超时、重定向与代理策略；其中 `MangaCatalogSyncHandler.syncTencent` 每次同步仍临时创建 `HttpClient`，其余多数静态/成员 `HttpClient` 缺少统一的停机生命周期管理；
2. 已有 `ProviderResilienceGuard` 仅覆盖了 `BangumiService`、`FastPlaybackResolver`、`SeoRenderService`、`BilibiliHttpClient` 与 `ExternalService`，而 `RuleEngine`、`CatalogSyncHandler`、`CatalogRankingService`、`CoverCacheService`、`MangaRuleEngine`、`CopyMangaHttpDetailService`、`CopyMangaHttpReaderService`、`CopyMangaBrowserSource`、`MangaCatalogSyncHandler`、`TencentPlainDecoder` 尚未接入舱壁与断路器；且 `BilibiliHttpClient.classPage` 由后台批量同步复用，与在线漫画阅读共用同一断路器 key，存在后台批量抖动误伤在线读链路的风险。

本变更作为 **Wave 4-A**，坚持“行为改动与目录拆包严格分离”的原则，在不搬动任何业务包的前提下，完成统一 `ExternalHttpClients` 工厂、全量外部源韧性覆盖（隔离在线流量与后台同步）以及 ArchUnit 永久防回流门禁。

## What Changes

1. **新增统一 `ExternalHttpClients` 工厂（`config/ExternalHttpClients`）**：
   - 按不可变规格键（连接超时、重定向策略、HTTP 版本、代理模式 `SYSTEM`/`DIRECT`/`EXPLICIT` 及代理主机端口）缓存并复用长生命周期 `HttpClient`，实现 `AutoCloseable` 并通过 `@PreDestroy` 统一优雅关闭全部实例；
   - 保持现有代理语义 100% 兼容：哔哩/拷贝留空严格显式直连（`NO_PROXY`）、非法严格代理仍抛出既有 `IllegalArgumentException` 提示；Bangumi 可选代理兼容 `host:port` 默认 80 端口；拷贝目录同步非法代理继续告警降级直连；
   - 将全仓全部 17 处 `HttpClient.newBuilder()` 迁移至 `ExternalHttpClients`（含将 `FastPlaybackResolver` 收敛为可注入组件、消除 `MangaCatalogSyncHandler.syncTencent` 每次同步新建客户端、消除生产代码中的裸 `HttpClient.newBuilder()`）。
2. **扩展 `ProviderResilienceGuard` 与全外部源覆盖（在线/后台隔离）**：
   - 为 `ProviderResilienceGuard` 补充面向 `HttpResponse` 的统一受保护调用能力（`executeHttp`），对传输异常及 `429`/`5xx` 记为上游故障并驱动三态断路器，对业务/资源 `4xx`（400/401/403/404 等非 429）不误触发熔断且透传原始响应，保留各调用方既有退避、负缓存与报错契约；
   - 将所有未覆盖外部源接入 `ProviderResilienceGuard`，并严格区分**在线交互 key**（如 `bilibili`、`copymanga`、`tencent`、`cover`、`rule:<host>`、`manga-rule:<host>`）与**后台同步 key**（如 `sync:bilibili`、`sync:copymanga`、`sync:tencent`、`sync:bangumi`、`sync:anilist`、`sync:catalog:<host>`），确保后台同步故障不拖垮或误熔断用户在线播放/看漫链路。
3. **新增第 8 条 ArchUnit 硬门禁**：
   - 在 `ArchitectureRulesTest` 中禁止全仓除 `com.mangashelf.config.ExternalHttpClients` 外的任何生产类直接调用 `HttpClient.newBuilder()` 或 `HttpClient.newHttpClient()`（0 例外）。

## Capabilities

无数据库迁移，无外部 HTTP API 路径、参数或响应体变更（`skip_specs: true`）。

## Impact

- 零 Flyway DDL，零包路径搬家，仅涉及 `config` 与 `external`（含 `external.manga`）的 HTTP 客户端获取与韧性包裹；
- 回滚安全：保留 `mangashelf.resilience.enabled=false` 运行时一键旁路开关，且单波独立提交可直接 `git revert`。
