## Context

继 Wave 1-A（`2026-12-02-enforce-module-boundaries-and-resource-hygiene`）之后，按照 `docs/BACKEND_AUDIT.md` §2.4、§3、§7 规划执行 Wave 1-B，清理全仓最后 2 处 Controller 裸 `JdbcTemplate` 并拆解全仓最大的两处超千行巨类（`BangumiService` 1,590 行、`SeoController` 1,405 行）。

## Goals / Non-Goals

**Goals:**
- 全仓 22 个 REST Controller 彻底实现零 `JdbcTemplate`（ArchUnit 0 豁免）。
- `SeoController` 瘦身为纯 HTTP 控制器；其 `HttpClient` 移入 `SeoRenderService` 并补齐 `@PreDestroy` 关闭。
- `BangumiService` 剥离 SQL、纯解析/匹配算法与 `.ics` 序列化后体积缩减过半且零 `JdbcTemplate`。
- 全部既有对外方法签名、公开 record、HTTP 端点、缓存头与测试行为 100% 保持兼容。

**Non-Goals:**
- 本轮不拆解 `CatalogRankingService` / `RecommendationService` / `ExternalController` 路由（留待后续波次按需拆分）。
- 本轮不改数据库表结构或外部 API 契约。

## Decisions

### D1：`MangaProgressController` → `MangaProgressRepository`
- `external_manga_progress` 读写及 `manga_catalog_items` 封面回退 SQL 全部收敛至 `external/manga/MangaProgressRepository`。
- `MangaProgressController` 仅保留参数校验、版本号 409 冲突封装与 HTTP 映射，不引入多余的空 Service 透传层（符合 `AGENTS.md` 精简原则）。

### D2：`SeoController` → `SeoRepository` + `SeoRenderService`
- `SeoRepository` 封装所有只读 SQL（站点统计、地区榜单、日历预览、Sitemap Top 1000 番剧/漫画、番剧与漫画详情查询）。
- `SeoRenderService` 封装榜单元数据、FAQ 知识、Markdown/XML/HTML/JSON-LD 组装以及 IndexNow 提交，并管理单个可关闭 `HttpClient`（`@PreDestroy` 释放）。
- `SeoController` 仅负责解析请求 `baseUrl`、鉴权标注、调用 `SeoRenderService` 并组装 `ResponseEntity` 与 `CacheControl` 头。

### D3：`BangumiService` → `BangumiRepository` + `BangumiTitleMatcher` + `BangumiCalendarIcs`
- `BangumiRepository` 统一收口 `bangumi_subjects` 读写及 Bangumi 元数据对 `external_catalog_items` 的绑定/封面回填 SQL，成为 `bangumi_subjects` 主仓储。
- `BangumiTitleMatcher` 收敛全部无状态文本/JSON 解析与匹配算法（标题规范化、bigram 相似度、季度号提取、v0 Infobox 提取、`bangumi-data` 放送时刻解析、AniList 最佳匹配、图片 URL SSRF 白名单）。
- `BangumiCalendarIcs` 封装 RFC 5545 `.ics` 导出与转义。
- `BangumiService` 保留面向 `ExternalController` / `ExternalCatalogService` / `RecommendationService` / `BangumiSyncHandler` 的稳定门面与静态转发入口，确保零调用方破坏。

## Risks / Trade-offs

- [纯重构期间 SQL 字符串或映射字段遗漏] → 逐方法完整搬迁 SQL 与 RowMapper，不改查询语义，并用全量 133+ 项单测与真实容器集成测试验证。
- [静态工具方法移动导致既有单测或同包调用方编译失败] → 在 `BangumiService` / `SeoController` 保留单行静态转发委托，避免大面积触碰无关调用方。

## 实测与落地记录（2026-12-02）

- **文件体积实测变化**：
  - `MangaProgressController.java`：151 → **79 行**（提取 `MangaProgressRepository.java` 116 行）
  - `SeoController.java`：1,405 → **174 行**（提取 `SeoRepository.java` 334 行、`SeoRenderService.java` 989 行）
  - `BangumiService.java`：1,597 → **960 行**（提取 `BangumiRepository.java` 277 行、`BangumiTitleMatcher.java` 412 行、`BangumiCalendarIcs.java` 73 行）
  - 全仓超过 1,000 行的超巨型 Java 文件从 **2 个降至 0 个**。
- **ArchUnit 门禁收紧**：全仓 22 个 REST Controller 零 `JdbcTemplate` 豁免（`controllersMustNotDependOnJdbcTemplate` 0 例外）；新增 `bangumiServiceMustNotDependOnJdbcTemplate` 防止 SQL 回流。
- **全量验证**：`server/mvnw -f server/pom.xml -B clean test` **137/137 通过**（新增 `MangaProgressControllerTest` 3 项 + `ArchitectureRulesTest` 1 项，耗时 `53.516 s`）。详见 `docs/validation/decompose-seo-progress-and-bangumi.md`。
