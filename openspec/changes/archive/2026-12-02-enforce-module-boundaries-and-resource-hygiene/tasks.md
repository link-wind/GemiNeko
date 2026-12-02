## 1. 架构决策与依赖解环

- [x] 1.1 新增 `docs/adr/ADR-001-modular-monolith-and-ownership.md`，确立模块数据所有权与跨模块只读例外治理规则
- [x] 1.2 在 `catalog.CatalogService` 暴露公开更新方法并移除 `external.CatalogItemWriter` 对 `works` 表的直接 SQL 写入
- [x] 1.3 将 `VerifyJobHandler` 归位 `storage`、`ChapterParseHandler` 归位 `catalog`、`ScheduledSyncService` 归位 `external`，彻底消除 3 组 `ingestion` 双向循环依赖

## 2. 资源生命周期、CAS 锁与过时 API 修复

- [x] 2.1 修复 `JobEventsStream` 每次 SSE 新建未关闭虚拟线程执行器的问题，并为 `JobExecutor`、`BangumiService`、`MangaDiscoveryService` 补充 `@PreDestroy` 优雅关闭
- [x] 2.2 修复 `MangaCatalogSyncHandler` 动态新建未关闭 `HttpClient` 问题（`try-with-resources` 释放），复用 `SearchController` 与 `ExternalRepository` 的 `ObjectMapper`，替换 `JobDispatcher` 过时的 `confirm.isAck()` 为 `confirm.ack()`
- [x] 2.3 将 `SharedCacheHelper.unlock(key, token)` 升级为 Redis Lua CAS 校验删除，补充 `SharedCacheHelperTest` 单元测试验证令牌匹配与误删防护

## 3. ArchUnit 门禁、全量验证与归档

- [x] 3.1 在 `server/pom.xml` 引入支持 Java 25 的 `archunit-junit5`，编写 `ArchitectureRulesTest` 锁死模块边界、Controller 裸 `JdbcTemplate` 豁免清单与跨模块 `Repository` 冻结基线
- [x] 3.2 运行全量后端测试（含单测、ArchUnit、可靠性 IT 与混合检索 IT），确认零回归且 `isAck()` 过时警告清零，写入 `docs/validation/enforce-module-boundaries-and-resource-hygiene.md` 并归档变更
