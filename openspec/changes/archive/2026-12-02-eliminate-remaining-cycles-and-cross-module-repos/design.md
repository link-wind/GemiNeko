## Context

Wave 1-A 将顶层模块循环从 `4 组 2-cycle + 2 组 3-cycle` 收敛至 `1 组`（`config <-> identity`），将跨模块 `Repository` 引用从 26 处收紧至 16 处；Wave 1-B 清零了全部 Controller 裸 `JdbcTemplate` 并拆解了 SEO 与 Bangumi 超千行巨类。Wave 1-C 完成模块边界的最后一公里收口。

## Goals / Non-Goals

**Goals:**
- 全仓 10 个顶层模块形成 **0 循环的严格有向无环图（DAG）**。
- 全仓跨模块直连内部 `Repository` 降至 **0 处**，ArchUnit 彻底移除冻结白名单。
- 零新增 Spring Bean 循环依赖、零 DDL、零外部 API 破坏。

**Non-Goals:**
- 不改变任何表结构、事务边界或 SQL 语义。
- 不为未来需求额外引入抽象工厂或接口/实现双份目录，直接复用各模块既有核心 `@Service`（`JobCreationService`、`AssetAccessService`、`CatalogService`、`AnimationService`）。

## Decisions

### D1：用最小端口接口 `config.RequestPrincipal` 解耦 `config <-> identity`
- `RequestObservabilityFilter` 仅需从 Spring Security Principal 读取 `UUID id()` 写入 SLF4J MDC。
- 在 `com.mangashelf.config` 定义 `public interface RequestPrincipal { UUID id(); }`，由 `identity.CurrentUser` 实现；`RequestObservabilityFilter` 改为 `instanceof RequestPrincipal`。
- 解耦后 `config` 不再引用任何业务模块，全仓 10 模块形成严格 DAG。

### D2：跨模块数据访问统一经由归属模块公开 `@Service`
- 复用既有 4 个核心模块服务作为公开门面，不新建冗余转发类：
  - `ingestion.JobCreationService`
  - `storage.AssetAccessService`
  - `catalog.CatalogService`
  - `animation.AnimationService`
- 10 个跨模块调用方（`UploadService`、`ExternalCatalogService`、`PublicationService`、`ExportService`、`CatalogService`、`ChapterParseHandler`、`AnimationService`、`AnimationVerifyHandler`、`SearchService`、`IndexBuildHandler`）全部移除异模块 `Repository` 依赖。
- 经静态依赖图核对，所有调用方向严格沿着既有模块单向边（如 `retrieval -> animation -> catalog -> storage -> ingestion`），不会引入任何新循环或 Spring Bean 构造环。

### D3：ArchUnit 门禁零例外锁死
- `ArchitectureRulesTest.noTopLevelModuleCycles()`：移除 `config -> identity` 例外，任何顶层模块循环直接失败。
- `ArchitectureRulesTest.noCrossModuleRepositoryDependencies()`：移除 `FROZEN_CROSS_MODULE_REPOSITORIES`，全仓任何跨模块直接依赖 `*Repository` 直接失败。

## Risks / Trade-offs

- [构造器参数变更影响既有直接 `new` 调用的单测] → 全仓检索确认仅 `SearchServiceTest` 直接 `new SearchService(...)`，同步更新为 mock `CatalogService` 与 `AnimationService`；其余服务与 Handler 均由 Spring 容器装配，全量集成测试直接验证装配无环。

## 实测与落地记录（2026-12-02）

- **ArchUnit 额外发现并清零**：首次启用 `configMustNotDependOnOtherModules` 时捕获到 `config.WebConfig`（19 行，仅注册 `CurrentUserResolver` / `OptionalAuthUserResolver`）仍引用 `identity`；将其归位为 `identity.IdentityWebConfig` 后，`config` 实现对全仓其他模块 0 依赖，10 个顶层模块构成严格 DAG。
- **全量验证**：`server/mvnw -f server/pom.xml -B clean test` **138/138 通过**（耗时 `55.213 s`），7 条 ArchUnit 零例外规则与全部 Spring 容器 / Testcontainers 集成测试通过。详见 `docs/validation/eliminate-remaining-cycles-and-cross-module-repos.md`。
