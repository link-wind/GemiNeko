## Why

Wave 1-A 建立了 ArchUnit 门禁并消除了跨模块写表与 `ingestion` 循环依赖，但 `docs/BACKEND_AUDIT.md` 中仍残留两类高优先级结构债：
1. 2 个 Controller（`MangaProgressController`、`SeoController`）直接持有 `JdbcTemplate` 执行 SQL，且 `SeoController` 单文件达 1,405 行，混杂 SQL、榜单聚合、HTML/JSON-LD 渲染与未关闭的 `HttpClient`；
2. `BangumiService` 单文件达 1,590 行，直接持有 `JdbcTemplate` 并耦合 HTTP 拉取、封面代理、标题匹配、Infobox/`bangumi-data` 解析、`.ics` 日历导出与高清回填 6 类职责。

本变更作为 Backend V2.1 增量迁移的 **Wave 1-B**，在保持零 Flyway DDL 与零外部 HTTP API 变更的前提下，彻底清零全仓 Controller 裸 `JdbcTemplate` 豁免并将两处超千行巨类拆分为职责单一的协作组件。

## What Changes

1. **下沉 `MangaProgressController` 数据访问**：提取 `external/manga/MangaProgressRepository`，Controller 仅保留参数校验、并发冲突响应组装与路由映射。
2. **拆解 `SeoController`（1,405 行）**：提取 `external/SeoRepository`（只读 SEO SQL 聚合）与 `external/SeoRenderService`（`/robots.txt`、`/llms.txt`、`/sitemap.xml`、爬虫 HTML/JSON-LD 渲染与带 `@PreDestroy` 关闭的 IndexNow 推送），`SeoController` 瘦身为纯 HTTP 门面（零 `JdbcTemplate`、零 `HttpClient`）。
3. **拆解 `BangumiService`（1,590 行）**：提取 `external/BangumiRepository`（收口 `bangumi_subjects` 读写与目录关联 SQL，移除 `BangumiService` 中的 `JdbcTemplate`）、`external/BangumiTitleMatcher`（标题规范化、相似度评分、季度提取、v0 Infobox 与 `bangumi-data` 解析、AniList 匹配与图片白名单校验）、`external/BangumiCalendarIcs`（RFC 5545 `.ics` 导出）；`BangumiService` 保持对外公开接口与兼容转发方法稳定。
4. **收紧 ArchUnit 门禁**：`ArchitectureRulesTest` 彻底移除 `SeoController` 与 `MangaProgressController` 豁免（全仓 22 个 Controller 零 `JdbcTemplate`），并锁死 `BangumiService` 不得直接依赖 `JdbcTemplate`。

## Capabilities

无外部协议或数据库表结构变更（`skip_specs: true`）；所有 141 个 HTTP 端点、响应字段及缓存/鉴权头 100% 保持兼容。

## Impact

- 后端文件集中于 `server/src/main/java/com/mangashelf/external/` 及对应测试与 `ArchitectureRulesTest`。
- 零数据库迁移，零前端改动，可随时 `git revert` 无损回滚。
