## Why

Wave 4-A 已完成全仓 17 处 `HttpClient` 的统一工厂收口与外部源韧性覆盖，但仓库中仍存在最后一处结构性失衡（`docs/BACKEND_AUDIT.md` §2.1 & §4）：
1. 其余 9 个顶层业务/能力模块（`identity`、`catalog`、`library`、`animation`、`storage`、`ingestion`、`retrieval`、`integration`、`config`）均只有 298–2,141 行、职责清晰且由 ArchUnit 锁成 DAG，而 `external` + `external.manga` 两包聚集了 **65 个文件、约 1.6 万行代码（占全仓近 57%）**，混杂了 SEO 预渲染、第三方站点爬虫/解码、番剧目录/播放/Bangumi、漫画目录/进度、评分榜与推荐发现五类职责；
2. 实测依赖图显示：`SeoController` / `SeoRenderService` / `SeoRepository`（1,513 行）与 `external` 其余 62 个类之间依赖数为 `0`，本就是独立孤岛；而 `ExternalController` 单文件承载 37 个端点（449 行），同时横跨规则源、播放、弹幕、番剧目录、Bangumi 与评分榜管理。

本变更作为 **Wave 4-B**，坚持“零业务行为变更、不动其余 9 个健康顶层包”的外科手术原则：独立 `com.mangashelf.seo` 顶层模块、将 `com.mangashelf.external` 内部按严格单向 DAG 拆分为 4 个清晰子包（`provider` / `anime` / `manga` / `discovery`）、将 `ExternalController` 拆分为 5 个职责单一的 Controller（100% 兼容既有 HTTP 路径与 JSON 契约），并用新增 ArchUnit 规则永久锁死新边界。

## What Changes

1. **独立顶层 `com.mangashelf.seo` 模块**：
   - 将 `SeoController`、`SeoRenderService`、`SeoRepository`（及对应 `SeoControllerTest`）迁至 `com.mangashelf.seo`；
   - 自动纳入顶层 11 模块 DAG 门禁，新增门禁禁止 `seo` 与 `external` 互相依赖。
2. **在 `com.mangashelf.external` 内部建立严格无环的四子包分层（清空根包）**：
   - `external.provider`（28 类）：所有第三方 HTTP 客户端、声明式规则引擎、播放快解、图片解码、封面缓存、纯评分/标签/繁简归一化工具与同步评分回调端口 `CatalogScoreRecomputer`——**零向上依赖**；
   - `external.anime`（24 类）：外部番剧目录、剧集/播放/弹幕编排、Bangumi 元数据/时刻表/ICS、定时同步与拆分后的番剧侧 Controller（含共用 `CoverResponseSupport`）——**仅向下依赖 `provider`**；
   - `external.manga`（7 类）：外部漫画目录、进度、源统一端点与同步任务——**仅向下依赖 `provider`，与 `anime` 零耦合**；
   - `external.discovery`（9 类）：评分榜（实现 `CatalogScoreRecomputer`）、推荐、多源漫画聚合发现、漫画↔番剧双向关联及评分管理 Controller——**顶层聚合消费层，单向依赖 `anime`/`manga`/`provider`**。
3. **拆解 37 端点的 `ExternalController`（100% 路由与契约兼容）**：
   - 拆分为 `ExternalSourceController`（11 端点）、`ExternalPlaybackController`（4 端点）、`ExternalCatalogController`（10 端点，含目录封面代理）、`BangumiController`（9 端点，含 Bangumi 封面/横幅/日历/ICS）与 `CatalogRankingController`（3 端点，落位 `external.discovery`），共 37 端点逐一保持原 URL、HTTP 方法、参数、状态码、响应头与 JSON 字段不变；
   - 抽离 `CoverResponseSupport` 复用 ETag/304 响应逻辑，避免重复代码。
4. **升级 ArchUnit 架构门禁（8 条 → 10 条，零例外）**：
   - 新增规则 #9：`seo` 与 `external` 严禁双向依赖；
   - 新增规则 #10：`external` 下禁止新增裸根包类，4 个子包（`provider`/`anime`/`manga`/`discovery`）构成严格 DAG，且 `provider` 不得依赖上层、`anime` 与 `manga` 互不依赖且不得反向依赖 `discovery`。

## Capabilities

无数据库迁移，无外部 HTTP API 路径、参数、状态码或响应字段变化（`skip_specs: true`）。

## Impact

- 零 Flyway DDL，其余 9 个健康顶层包（`identity`/`catalog`/`library`/`animation`/`storage`/`ingestion`/`retrieval`/`integration`/`config`）零生产代码改动；
- 单波独立提交，随时可整体 `git revert` 无损回滚。
