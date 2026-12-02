## Why

Wave 0 现状审计（[docs/BACKEND_AUDIT.md](../../../docs/BACKEND_AUDIT.md)）暴露出三类急需在后续重构前止血的架构与运行时隐患：① `ingestion` 与 `catalog`/`storage`/`external` 存在 3 组双向循环依赖与 2 组 3-节点循环，`external.CatalogItemWriter` 跨模块直接 `UPDATE works` 破坏单写所有权；② 仓库缺少自动架构约束测试，历史 26 处跨模块 `Repository` 引用与 Controller 裸 `JdbcTemplate` 无防回流护栏；③ 存在每次 SSE 新建虚拟线程执行器不关闭、同步任务反复新建未关闭 `HttpClient`、`SharedCacheHelper.unlock` 未校验锁令牌、多处自建线程池缺少 `@PreDestroy`、`new ObjectMapper()` 重复构造及 `confirm.isAck()` 过时警告等明确资源与安全隐患。依据 Backend V2.1 Wave 1-A 切片方案，本变更零 DDL、零 API 变动落地架构护栏并根治上述隐患。

## What Changes

- 引入支持 Java 25 的 `archunit-junit5`，新增 `ArchitectureRulesTest` 纳入 CI 自动门禁：硬性禁止 `ingestion` 反向依赖业务模块、硬性禁止新增 Controller 注入 `JdbcTemplate`、硬性禁止 `external` 直接 `UPDATE works`，并通过历史冻结清单（`FreezingArchRule` / 精确允许清单）防堵新增跨模块 `Repository` 违规。
- 新增 `docs/adr/ADR-001-modular-monolith-and-ownership.md`，确立模块化单体与每张业务表唯一写入所有者原则及跨模块只读例外治理规则。
- 在 `catalog.CatalogService` 暴露公开命令 `updateWorkDescription(UUID, String)`，使 `external.CatalogItemWriter` 不再持有裸 `JdbcTemplate` 直写 `works`；将 `VerifyJobHandler` 归位 `storage`、`ChapterParseHandler` 归位 `catalog`、`ScheduledSyncService` 归位 `external`，一次性消除全部 3 组 `ingestion` 循环依赖与 2 组 3-节点循环。
- 治理 5 处已确认的资源与安全隐患：复用 `JobEventsStream` 虚拟线程执行器、`MangaCatalogSyncHandler` 复用可关闭 `HttpClient`、为 `JobExecutor`/`BangumiService`/`MangaDiscoveryService` 补齐 `@PreDestroy`、`SharedCacheHelper.unlock` 改为 Redis Lua CAS 校验令牌后删除、复用注入的 `ObjectMapper`，并消除 `JobDispatcher` `confirm.isAck()` 过时警告。

## Capabilities

### New Capabilities

### Modified Capabilities

> 本变更为纯后端架构重构、依赖护栏与资源生命周期修复，不改变任何外部 HTTP API 契约或对外产品行为，已按 OpenSpec 约定在 `.openspec.yaml` 中标记 `skip_specs: true`。

## Impact

- 影响范围：`server/pom.xml`、`server/src/main/java/com/mangashelf/{catalog,config,external,ingestion,retrieval,storage}/`、`server/src/test/java/com/mangashelf/{ArchitectureRulesTest,config/SharedCacheHelperTest}.java`、`docs/adr/ADR-001-modular-monolith-and-ownership.md`、`docs/validation/enforce-module-boundaries-and-resource-hygiene.md`。
- 不含任何 Flyway SQL 迁移或对外 API 契约变更，可随时 `git revert` 秒级回滚。
