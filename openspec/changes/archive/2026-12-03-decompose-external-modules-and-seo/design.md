# Design: Wave 4-B 独立 SEO 模块与拆解 external 四子包分层

## 1. 架构目标与约束

- **零行为变更、零 API 破坏**：不修改任何业务逻辑、数据库表结构或 HTTP 契约；所有 37 个原 `ExternalController` 端点的路径、HTTP 方法、请求参数、鉴权注解、状态码、ETag/Cache-Control 与 JSON 结构 100% 保持原样。
- **不动健康顶层模块**：`identity`、`catalog`、`library`、`animation`、`storage`、`ingestion`、`retrieval`、`integration`、`config` 保持原包路径，避免全仓无收益的 `package/import` 噪声。
- **数学级无环分层**：静态依赖图保证 `seo` 与 `external` 零互引，`external` 内部 4 个子包严格形成单向分层 DAG。

## 2. 目标模块与包归属矩阵

### 2.1 新独立顶层模块 `com.mangashelf.seo`（3 类）
- `SeoController`、`SeoRenderService`、`SeoRepository`（测试迁移至 `com.mangashelf.seo.SeoControllerTest`）。
- 依赖：`config`、`identity`；对 `external` 依赖数为 0。

### 2.2 `com.mangashelf.external` 四子包归属与单向依赖方向

```text
com.mangashelf.external.discovery ──┬──> com.mangashelf.external.anime ──┐
                                    ├──> com.mangashelf.external.manga ──┼──> com.mangashelf.external.provider
                                    └────────────────────────────────────┘
```

- **`external.provider`**（底层外部源协议/解码/缓存/纯工具，**禁止依赖 `anime`/`manga`/`discovery`**）：
  - 共享基础与回调端口：`CatalogScoreRecomputer`（新建 2 方法接口：`recomputeAnimeScores()` / `recomputeMangaScores()`，由 `discovery.CatalogRankingService` 实现，消除同步任务对 `discovery` 的反向依赖）、`HotspotCacheKeys`、`TraditionalToSimplified`、`TagNormalizer`、`CatalogRanking`、`MangaMatcher`、`BoundedTtlCache`、`CoverCacheService`。
  - 番剧上游接入：`RuleEngine`、`FastPlaybackResolver`。
  - 漫画上游协议与适配器：`MangaSource`、`MangaPageDecoder`、`BilibiliHttpClient`、`BilibiliReaderService`、`BilibiliMangaSource`、`CopyMangaHttpDetailService`、`CopyMangaHttpReaderService`、`CopyMangaBrowserSource`、`MangaBrowserResolveService`、`BrowserPlanMangaSource`、`MangaRuleEngine`、`RuleMangaSource`、`MangaSourceRuleRepository`、`MangaRuleSourceLoader`、`MangaSourceRegistry`、`MangaSectionsService`、`TencentNonceDecoder`、`TencentPlainDecoder`。
- **`external.anime`**（外部番剧目录、剧集/播放/弹幕、Bangumi 与定时同步，**仅允许依赖 `provider`**）：
  - 数据模型与仓储：`ExternalSource`、`ExternalEpisode`、`ExternalCatalogItem`、`ExternalRepository`、`ExternalCatalogRepository`、`DanmakuRepository`、`BangumiRepository`。
  - 服务与任务：`ExternalService`、`ExternalCatalogService`、`CatalogItemWriter`、`BangumiService`、`BangumiTitleMatcher`、`BangumiCalendarIcs`、`RuleLineMatcher`、`ExternalResolveHandler`、`CatalogSyncHandler`、`BangumiSyncHandler`、`ScheduledSyncService`。
  - 入口控制器与辅助：`ExternalSourceController`、`ExternalPlaybackController`、`ExternalCatalogController`、`BangumiController`、`EpisodeProgressController`、`CoverResponseSupport`。
- **`external.manga`**（瘦身后的外部漫画目录、进度与源统一入口，**仅允许依赖 `provider`，与 `anime` 零依赖**）：
  - `MangaCatalogRepository`、`MangaCatalogController`、`MangaCatalogSyncHandler`、`MangaProgressRepository`、`MangaProgressController`、`MangaSourceController`、`ExternalMangaController`。
- **`external.discovery`**（顶层聚合、评分榜、推荐、多源发现与跨源关联，**仅允许向下依赖 `anime`/`manga`/`provider`**）：
  - `CatalogRankingService`（实现 `CatalogScoreRecomputer`）、`CatalogRankingController`、`RecommendationService`、`RecommendationController`、`MangaDiscoveryService`、`MangaDiscoveryController`、`MangaWarmup`、`CatalogLinkController`、`CatalogLinkRepository`。

## 3. `ExternalController` 37 端点精确拆分映射

| 目标 Controller | 归属包 | 端点清单（前缀均为 `/api/v1`） | 数量 |
| --- | --- | --- | ---: |
| `ExternalSourceController` | `external.anime` | `POST /admin/external-sources`、`GET /external-sources`、`POST /admin/external-sources/{id}/toggle`、`DELETE /admin/external-sources/{id}`、`POST /works/{workId}/external-search`、`POST /works/{workId}/external-episodes/parse`、`POST /works/{workId}/external-episodes`、`GET /works/{workId}/play-target`、`GET /works/{workId}/external-meta`、`GET /works/{workId}/external-episodes`、`DELETE /external-episodes/{id}` | 11 |
| `ExternalPlaybackController` | `external.anime` | `POST /external-episodes/{id}/resolve`、`GET /external-episodes/{id}/resolve`、`GET /danmaku`、`POST /danmaku` | 4 |
| `ExternalCatalogController` | `external.anime` | `POST /admin/catalog-sync`、`GET /admin/catalog-sync`、`GET /catalog-items`、`GET /catalog-items/genres`、`GET /catalog-covers/{itemId}`、`GET /catalog-items/{id}/episodes`、`POST /catalog-items/{id}/extra-lines`、`GET /catalog-items/{id}/play-target`、`GET /catalog-items/{id}`、`POST /catalog-items/{id}/materialize` | 10 |
| `BangumiController` | `external.anime` | `POST /admin/bangumi-sync`、`GET /admin/bangumi-sync`、`POST /admin/bangumi-enrich`、`POST /admin/anime-hd-enrich`、`GET /bangumi-banners/{subjectId}`、`GET /bangumi-covers/{subjectId}`、`GET /calendar`、`GET /calendar/seasons`、`GET /calendar/ics` | 9 |
| `CatalogRankingController` | `external.discovery` | `POST /admin/catalog-ranking/recompute`、`POST /admin/catalog-ranking/enrich-anime`、`POST /admin/catalog-ranking/enrich-manga` | 3 |

合计 **37 端点**，与原 `ExternalController` 一一对应，零增删改。

## 4. ArchUnit 门禁扩展（8 → 10 条）

1. **`seoAndExternalMustNotDependOnEachOther`**（规则 #9）：`com.mangashelf.seo..` 不得依赖 `com.mangashelf.external..`，反之亦然；
2. **`externalSubpackagesMustFormStrictLayerDag`**（规则 #10）：
   - `com.mangashelf.external` 根包不得存在任何直属生产类（全部归入 `provider`/`anime`/`manga`/`discovery` 四子包）；
   - `external.provider..` 不得依赖 `external.anime..` / `external.manga..` / `external.discovery..`；
   - `external.anime..` 不得依赖 `external.manga..` / `external.discovery..`；
   - `external.manga..` 不得依赖 `external.anime..` / `external.discovery..`。
3. 既有 `configMustNotDependOnOtherModules` 与 `ingestionMustNotDependOnBusinessModules` 补充覆盖 `..seo..`，确保 `config` 和 `ingestion` 同样不得反向依赖 `seo`。

## 5. 验证策略

1. **端点零回归契约验证**：新增 `ExternalControllerRoutesContractTest`（通过 Spring MVC 注解扫描或 `RequestMappingHandlerMapping` 核验拆分后 5 个 Controller 精确注册了原 `ExternalController` 全部 37 条 `(HTTP method, path)` 路由，无重复冲突、无遗漏）；
2. **ArchUnit 10/10 全绿**；
3. **独立只读二审（Gemini 4 Neon `xhigh`）** + 全量 Java 25 Maven 测试（含 PG 18 + RabbitMQ 4 容器 IT）+ `npm --prefix web run build` + `openspec validate --all --strict`。

## 6. 2026-12-03 独立只读二审与实测结果

- **独立只读二审结论**：通过（0 Critical、0 Major、3 Minor、5 Nit）。全部 3 项 Minor 与 5 项 Nit 均已修复：
  1. `CatalogSyncHandler` / `MangaCatalogSyncHandler` 的 `@Autowired` 构造器恢复为必填 `CatalogScoreRecomputer`（移除 `ObjectProvider` 静默回退），并新增 2 个单测锁定 `recomputeAnimeScores()` / `recomputeMangaScores()` 同步回调；
  2. `CatalogRankingService` 的回调方法显式添加 `@Override`；
  3. 强化 `ExternalControllerRoutesContractTest`，除 37 条 `(HTTP method, path)` 外同步锁死 `@RestController`、`@Validated`、无 `@Profile("worker")`、21 条 `@AuthUser` / 16 条公开或 `@OptionalAuthUser` 鉴权集合、`?banners` / `?catalog` 参数名及 `/api/v1/calendar/ics` 响应类型；
  4. ArchUnit 规则 #9 收紧为精确前缀 `com.mangashelf.seo..` / `com.mangashelf.external..`；
  5. 补齐 19 个迁移文件的 `package` 空行与 `import` 排序，删除未跟踪 `.DS_Store` 并修正 `proposal.md` 中 `external.anime` 类计数（24 类）。
- **实测结果**：
  - `server/mvnw test`（Java 25.0.5 + PG 18 + RabbitMQ 4）：**218/218 通过**（0 失败、0 错误、0 跳过，耗时 `01:24 min`），含 ArchUnit **10/10** 与 37 路由契约测试；
  - `npm --prefix web run build`：通过（`2.02s`）；
  - `python3 -m unittest discover -s processing/tests -v`：**4/4 通过**（`0.528s`）；
  - 9 个未受影响顶层模块生产代码 0 行改动，`com.mangashelf.external` 根包生产类清零（`0`）。
