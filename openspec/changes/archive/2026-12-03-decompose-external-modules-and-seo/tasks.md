## 1. 独立顶层 SEO 模块与同步评分回调端口

- [x] 1.1 将 `SeoController`、`SeoRenderService`、`SeoRepository` 迁出至顶层包 `com.mangashelf.seo`（同步迁移 `SeoControllerTest`）
- [x] 1.2 在 `com.mangashelf.external.provider` 新增 `CatalogScoreRecomputer` 接口（`recomputeAnimeScores` / `recomputeMangaScores`），为解除 `CatalogSyncHandler` / `MangaCatalogSyncHandler` 对 `CatalogRankingService` 的反向依赖铺路

## 2. `com.mangashelf.external` 四子包拆分与 `ExternalController` 瘦身

- [x] 2.1 迁移 27 个上游协议/解码/缓存/纯工具类至 `com.mangashelf.external.provider`（适当开放跨子包方法可见性，保持单向零向上依赖）
- [x] 2.2 迁移外部番剧目录/播放/弹幕/Bangumi/定时同步类至 `com.mangashelf.external.anime`，并将原 `ExternalController` 37 个端点按设计拆分为 `ExternalSourceController`、`ExternalPlaybackController`、`ExternalCatalogController`、`BangumiController`（共用 `CoverResponseSupport`）与 `external.discovery.CatalogRankingController`
- [x] 2.3 瘦身 `com.mangashelf.external.manga` 至 7 个目录/进度/源入口与同步类，将 `CatalogRankingService`（实现 `CatalogScoreRecomputer`）、`Recommendation*`、`MangaDiscovery*`、`MangaWarmup`、`CatalogLink*` 迁至 `com.mangashelf.external.discovery`
- [x] 2.4 同步调整测试包路径与 import（含 `NotificationEventOutboxIT` 与 `BangumiCoverCacheTest`），确保 `com.mangashelf.external` 根包零残留生产类

## 3. ArchUnit 门禁升级、契约测试与验收归档

- [x] 3.1 扩展 `ArchitectureRulesTest` 至 10 条零例外门禁（`config`/`ingestion` 禁反调 `seo`、`seo` 与 `external` 互不依赖、`external` 根包清空及 4 子包严格单向分层 DAG）
- [x] 3.2 新增 `ExternalControllerRoutesContractTest` 精确核验 5 个拆分 Controller 注册全部 37 条原路由且无冲突遗漏
- [x] 3.3 完成独立只读二审并修复全部问题，跑通 Java 25 全量后端测试（含 PG 18 / RabbitMQ 4 容器 IT）、Web 构建与 `openspec validate --all --strict`，产出 `docs/validation/decompose-external-modules-and-seo.md` 并归档提交
