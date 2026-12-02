## 1. 消除最后一组顶层模块循环（config <-> identity）

- [x] 1.1 新增 `config.RequestPrincipal`，由 `identity.CurrentUser` 实现，改造 `config.RequestObservabilityFilter` 并将 `WebConfig` 归位为 `identity.IdentityWebConfig`，彻底移除 `config` 对 `identity` 的直接依赖

## 2. 收口全部 16 处跨模块 Repository 依赖

- [x] 2.1 在 `ingestion.JobCreationService` 暴露任务查询与租约校验方法，移除 `storage.UploadService` 与 `animation.AnimationVerifyHandler` 对 `JobRepository` 的直接依赖
- [x] 2.2 在 `storage.AssetAccessService` 暴露资产/上传会话查询与核验登记方法，移除 `catalog`、`animation`、`integration`、`retrieval` 中 6 个类对 `AssetRepository`/`UploadSessionRepository` 的直接依赖
- [x] 2.3 在 `catalog.CatalogService` 与 `animation.AnimationService` 暴露必要查询与命令方法，移除 `external`、`integration`、`animation`、`retrieval` 中 5 个类对 `CatalogRepository`/`AnimationRepository` 的直接依赖，同步更新 `SearchServiceTest`

## 3. 门禁零例外、验证与归档

- [x] 3.1 收紧 `ArchitectureRulesTest` 实现零顶层模块循环与零跨模块 Repository 例外，同步更新 `docs/adr/ADR-001-modular-monolith-and-ownership.md`
- [x] 3.2 运行全量后端测试与 OpenSpec 校验，撰写 `docs/validation/eliminate-remaining-cycles-and-cross-module-repos.md` 并归档变更
