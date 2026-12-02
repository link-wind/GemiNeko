## Why

Wave 1-A 与 Wave 1-B 完成后，全仓 10 个顶层模块仍存在最后 2 项架构历史豁免：
1. `config <-> identity` 唯一残留循环依赖（源于 `config.RequestObservabilityFilter` 直接类型检查 `identity.CurrentUser`）；
2. `ArchitectureRulesTest` 冻结清单中剩余的 16 处跨模块直连内部 `Repository` 引用（分布在 `animation`、`catalog`、`external`、`integration`、`retrieval`、`storage` 6 个模块）。

本变更作为 Backend V2.1 模块化单体边界收敛的 **Wave 1-C**，在不修改数据库 schema 和外部 HTTP API 的前提下，一次性清零全仓顶层模块循环依赖（形成严格 10 模块 DAG）与全部跨模块 `Repository` 直接依赖。

## What Changes

1. **消除 `config <-> identity` 循环依赖**：在 `config` 定义最小接口 `RequestPrincipal`（仅暴露 `UUID id()`），由 `identity.CurrentUser` 实现；`RequestObservabilityFilter` 改为依赖 `RequestPrincipal`，使 `config` 对所有业务模块零反向依赖。
2. **收口全部 16 处跨模块 `Repository` 依赖至归属模块公开 Service**：
   - `ingestion.JobCreationService` 暴露 `findByUploadSession`、`isLeaseValid`，收口 `storage.UploadService` 与 `animation.AnimationVerifyHandler`（2 处）；
   - `storage.AssetAccessService` 暴露 `findAsset`、`findObjectKey`、`findObjectKeysByIds`、`registerVerifiedAsset`、`findUploadSession`，收口 `catalog.CatalogService`、`catalog.ChapterParseHandler`、`animation.AnimationService`、`animation.AnimationVerifyHandler`、`integration.ExportService`、`retrieval.IndexBuildHandler`（7 处）；
   - `catalog.CatalogService` 暴露 `findWork`、`findRevision`、`listRevisionPages`、`searchWorksByTitle`、`createWorkId`，收口 `external.ExternalCatalogService`、`integration.ExportService`、`animation.AnimationService`、`retrieval.SearchService`、`retrieval.IndexBuildHandler`（5 处）；
   - `animation.AnimationService` 暴露 `findAnimation`、`findRevision`、`findRevisionByOrigin`、`setRevisionOrigin`、`hasPageAdaptation`、`hasPublishedAnimationForWork`，收口 `integration.PublicationService` 与 `retrieval.SearchService`（2 处）。
3. **ArchUnit 门禁清零全部历史白名单**：删除 `config -> identity` 循环例外与 16 处跨模块 Repository 冻结名单，全仓实施「零模块循环 + 零跨模块 Repository + 零 Controller 裸 JdbcTemplate」硬门禁，同步更新 `ADR-001`。

## Capabilities

无外部 HTTP 契约或数据库表结构变更（`skip_specs: true`）。

## Impact

- 全部改动位于 `server/src/main/java/com/mangashelf/` 及对应单测与 `ADR-001`。
- 零数据库迁移，零前端改动，可随时 `git revert` 无损回滚。
