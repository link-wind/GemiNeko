# Wave 1-C 验证报告：全仓零模块循环与零跨模块 Repository 收口

> 变更：`eliminate-remaining-cycles-and-cross-module-repos`
> 日期：2026-12-02
> 环境：macOS / OpenJDK 25.0.5.0.3 / Spring Boot 4.1.2 / Docker Desktop 29.4.1 / ArchUnit 1.4.2
> 范围：零 Flyway DDL 变更、零外部 HTTP API 变更，完成 Wave 1 模块化单体边界收敛里程碑。

---

## 1. Wave 1（A + B + C）全周期架构治理成果总览

| 架构指标 | Wave 0 审计基线 | Wave 1-A | Wave 1-B | Wave 1-C（当前） | ArchUnit 门禁状态 |
| --- | --- | --- | --- | --- | --- |
| 顶层模块 2-节点循环依赖 | 4 组 | 1 组 | 1 组 | **0 组** | 零例外锁死（严格 10 模块 DAG） |
| 顶层模块 3-节点传递循环 | 2 组 | 0 组 | 0 组 | **0 组** | 同上 |
| `config` 反向依赖业务/身份模块 | 3 处 | 3 处 | 3 处 | **0 处** | 零例外锁死 |
| `ingestion` 反向依赖业务模块 | 3 处 | 0 处 | 0 处 | **0 处** | 零例外锁死 |
| 跨模块直连内部 `Repository` | 26 处 | 16 处 | 16 处 | **0 处** | 零例外锁死（删除全部冻结白名单） |
| Controller 直连 `JdbcTemplate` | 2 处 | 2 处 | 0 处 | **0 处** | 零例外锁死 |
| 跨模块直写业务表 | 1 处 | 0 处 | 0 处 | **0 处** | 零例外锁死 |
| 全仓 > 1,000 行超巨型 Java 文件 | 2 个 | 2 个 | 0 个 | **0 个** | — |

---

## 2. 本波次关键改动

1. **消除 `config <-> identity` 唯一残留循环**：
   - 新增 `config.RequestPrincipal`（仅含 `UUID id()`），由 `identity.CurrentUser` 实现；`config.RequestObservabilityFilter` 改用 `RequestPrincipal`。
   - 将原 `config.WebConfig`（仅注册 `CurrentUserResolver` / `OptionalAuthUserResolver`）归位为 `identity.IdentityWebConfig`。
2. **全部 16 处跨模块 `Repository` 收口至 4 个既有公开服务门面**：
   - `ingestion.JobCreationService`：新增 `findByUploadSession`、`isLeaseValid`，收口 `storage.UploadService` 与 `animation.AnimationVerifyHandler`。
   - `storage.AssetAccessService`：新增 `findAsset`、`findObjectKey`、`findObjectKeysByIds`、`registerVerifiedAsset`、`findUploadSession`，收口 `catalog.CatalogService`、`catalog.ChapterParseHandler`、`animation.AnimationService`、`animation.AnimationVerifyHandler`、`integration.ExportService`、`retrieval.IndexBuildHandler`。
   - `catalog.CatalogService`：新增 `createWorkId`、`findWork`、`findRevision`、`listRevisionPages`、`searchWorksByTitle`，收口 `external.ExternalCatalogService`、`integration.ExportService`、`animation.AnimationService`、`retrieval.SearchService`、`retrieval.IndexBuildHandler`。
   - `animation.AnimationService`：新增 `findAnimation`、`findRevision`、`findRevisionByOrigin`、`setRevisionOrigin`、`hasPageAdaptation`、`hasPublishedAnimationForWork`，收口 `integration.PublicationService` 与 `retrieval.SearchService`。
3. **零例外 ArchUnit 门禁**：`ArchitectureRulesTest` 升级为 7 条全量零例外规则，并同步补充 `docs/adr/ADR-001-modular-monolith-and-ownership.md` 演进记录。

---

## 3. 自动化验证结果

```bash
JAVA_HOME="/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home" \
  server/mvnw -f server/pom.xml -B clean test
```

- **结果**：`Tests run: 138, Failures: 0, Errors: 0, Skipped: 0`（总耗时 `55.213 s`，退出码 `0`）。
- **门禁验证**：`com.mangashelf.ArchitectureRulesTest` 7/7 全部零例外通过（涵盖 `configMustNotDependOnOtherModules`、`ingestionMustNotDependOnBusinessModules`、`catalogItemWriterMustNotWriteWorksViaJdbcTemplate`、`controllersMustNotDependOnJdbcTemplate`、`bangumiServiceMustNotDependOnJdbcTemplate`、`noCrossModuleRepositoryDependencies`、`noTopLevelModuleCycles`）。
- **装配与集成验证**：`WorkerLeaseFencingIT`、`OutboxReliabilityIT`、`HybridSearchBenchmarkIT` 完整启动 Spring Boot 容器并操作真实 PostgreSQL 18 + RabbitMQ 4，证明全部 10 个模块服务装配无循环且业务链路零回归。

---

## 4. 已知限制与下一阶段建议

- **同模块内部 SQL 散落仍可按需收口**：`AnimationService` / `ExportService` / `ExternalCatalogService` 仍有少量同模块或跨表只读 `JdbcTemplate` 查询，后续可随 **Wave 2（通用领域事件 Outbox + 搜索增量同步 + 外部源 Resilience4j 韧性 + OpenTelemetry 追踪）** 按需演进。
- **回滚方案**：零数据库迁移、零外部 API 变更，可随时 `git revert` 无损回退。
