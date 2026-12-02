# GemiNeko / MangaShelf 后端现状审计报告（Wave 0）

> 审计日期：2026-12-02  
> 审计基线：`main` `6533126`（工作区干净，仅产出本只读审计文档，未改动业务代码、生产配置或数据库）  
> 对照依据：Backend V2.1 架构设计、增量迁移计划（`BACKEND_MIGRATION.md` §2 & §9）、产品演进路线图与 [DESIGN.md](DESIGN.md)

---

## 1. 基线版本、构建与测试概况

| 维度 | 实测基线 | 代码/配置位置 |
| --- | --- | --- |
| Java / Spring Boot | OpenJDK `25.0.5` / Spring Boot `4.1.2`（Spring MVC + Spring JDBC 显式 SQL，无 ORM） | `server/pom.xml:10,21` |
| AI / 检索依赖 | Spring AI `2.0.2`（`spring-ai-starter-model-transformers` + `spring-ai-client-chat`），本地 ONNX `multilingual-e5-small`（384 维，MIT，Git LFS） | `server/pom.xml:23,130-146`、`server/models/` |
| 数据与中间件 | PostgreSQL 18（`pgvector` + `pg_trgm`）、Flyway `V1`–`V40`、RabbitMQ 4、Redis（可选开关）、SeaweedFS（S3 兼容，AWS SDK `2.39.6`） | `compose.yaml`、`server/src/main/resources/db/migration/` |
| 代码规模 | `server/src/main/java` 共 **161** 个 Java 文件、**25,748** 行；`web/src` React 19 + TS + Vite 7；`processing/` Python 3 固定任务入口 | `server/src/main/java/com/mangashelf/` |
| 构建与测试命令 | `server/mvnw -f server/pom.xml -B test`（**125/125** 通过：111 非容器单测 + 8 PG/RabbitMQ 可靠性 IT + 6 混合检索 IT）；`python3 -m unittest discover -s processing/tests`（4/4）；`npm --prefix web run build`；`openspec validate --all --strict`（13/13） | `.github/workflows/ci.yml` |
| 已有实测基线文档 | 读路径 `414.25 → 1,912.09 RPS`（p95 `89.52 → 22.36 ms`）、媒体直连与 304、故障注入、多实例双 API 演练、多语言检索 80 test / 26 中文留出盲测 | `docs/validation/benchmark-*.md`、`audit-and-measure-media-delivery.md`、`harden-reliable-jobs-and-fault-injection.md`、`multi-instance-deployment.md`、`upgrade-multilingual-embedding-and-rerank.md` |

---

## 2. Java 模块分布、依赖图与架构违规基线

### 2.1 现有包到 Backend V2.1 目标模块的映射

| 现有包（`com.mangashelf.*`） | 文件数 | 代码行数 | V2.1 目标归属 | 说明 |
| --- | ---: | ---: | --- | --- |
| `identity` | 24 | 1,517 | `domains/identity` | 用户、Session、邮箱验证码、API Token、SecurityConfig |
| `catalog` | 10 | 1,187 | `domains/catalog` + `reader` | 站内作品、章节、版本、页面清单 |
| `library` | 8 | 800 | `domains/library` | 统一收藏（作品/漫画/番剧目录）、阅读进度、跨类型历史与续看 |
| `animation` | 7 | 1,202 | `domains/catalog` + `playback` | 站内动画、版本、来源映射、受限播放、观看进度 |
| `storage` | 9 | 783 | `capabilities/media` | 预签名上传会话、资产登记与访问授权 |
| `ingestion` | 22 | 1,938 | `capabilities/jobs` | Jobs、Outbox、Lease 恢复、Worker 消费、Python 任务运行器、SSE、定时同步 |
| `retrieval` | 10 | 1,919 | `capabilities/search` | OCR 索引、零 OCR 结构化文档同步与混合重排、`VectorGate`、QA 端点 |
| `integration` | 3 | 308 | `capabilities/integration` | MangaWeaver 导出与成片发布协议 |
| `external` | 28 | 9,184 | `capabilities/provider` + `domains/discovery` + `playback` + `operations` | **职责高度混杂**：规则源、资源目录同步、直链解析、Bangumi 元数据/时刻表/ICS、评分榜、推荐、SEO 预渲染/IndexNow、弹幕、漫画番剧关联 |
| `external.manga` | 28 | 6,140 | `capabilities/provider` + `domains/reader` | 哔哩/拷贝/腾讯/浏览器规则漫画源、目录同步、聚合发现、外部漫画进度 |
| `config` | 11 | 713 | `infrastructure/*` | 全局异常、配置属性、`HotspotCache`、`SharedCacheHelper`、RabbitMQ/Redis/S3 装配、MDC 过滤器 |
| 根包 | 1 | 57 | `bootstrap` | `MangaShelfApplication`（通过 `--mangashelf.role=api/worker` 切换角色） |

> 仅 `external` + `external.manga` 两包即占全仓代码 **59.5%**（15,324 / 25,748 行）。

### 2.2 模块间依赖边与循环依赖（实测）

```text
animation   -> catalog, config, identity, ingestion, storage
catalog     -> config, identity, ingestion, storage
config      -> identity
external    -> catalog, config, identity, ingestion
identity    -> config
ingestion   -> catalog, config, external, identity, storage
integration -> animation, catalog, config, identity, storage
library     -> catalog, config, identity
retrieval   -> animation, catalog, config, identity, ingestion, storage
storage     -> config, identity, ingestion
```

**已识别循环依赖（4 组 2-节点循环 + 2 组 3-节点循环）**：
1. `catalog <-> ingestion`：`catalog.CatalogService` 触发任务；`ingestion.ChapterParseHandler` 与 `ingestion.ScheduledSyncService` 反向依赖 `catalog.CatalogRepository`（处理类放错包，应下沉回业务模块并通过 `JobHandler` 注册）。
2. `storage <-> ingestion`：`storage.UploadService` 创建任务；`ingestion.VerifyJobHandler` 反向依赖 `storage.AssetRepository` 与 `storage.UploadSessionRepository`（同理，`VerifyJobHandler` 应归属 `storage`）。
3. `external <-> ingestion`：`external` 触发目录/解析任务；`ingestion.ScheduledSyncService` 反向依赖 `external.ExternalCatalogRepository` 与 `external.ExternalRepository`（定时触发器应归属 `external`）。
4. `config <-> identity`：`config.RequestObservabilityFilter` 读取 `identity.CurrentUser`，而 `identity` 依赖 `config.ApiException`/`MangaShelfProperties`。
5. 3-节点传递循环：`catalog -> ingestion -> external -> catalog`、`catalog -> storage -> ingestion -> catalog`（均随上述 3 组 `ingestion` 反向依赖解开而自动消失）。

### 2.3 跨模块直连 `Repository` 清单（共 26 处）

| 调用方模块 | 代码位置 | 违规引用的内部 Repository | 建议收敛方向 |
| --- | --- | --- | --- |
| `animation` | `animation/AnimationService.java:3,12` | `catalog.CatalogRepository`, `storage.AssetRepository` | 改为调用 `CatalogService` / `AssetAccessService` 公开查询接口 |
| `animation` | `animation/AnimationVerifyHandler.java:7,12` | `ingestion.JobRepository`, `storage.AssetRepository` | 通过 `JobContext` 与 `storage` 公开接口访问 |
| `catalog` | `catalog/CatalogService.java:7,10` | `storage.AssetRepository`, `storage.UploadSessionRepository` | 改为调用 `storage` 公开绑定/校验服务 |
| `external` | `external/ExternalCatalogService.java:3` | `catalog.CatalogRepository` | 物化创建作品走 `CatalogService` 公开命令 |
| `ingestion` | `ingestion/ChapterParseHandler.java:3,6` | `catalog.CatalogRepository`, `storage.AssetRepository` | 迁回 `catalog` 模块（实现 `JobHandler` 端口） |
| `ingestion` | `ingestion/VerifyJobHandler.java:5,7` | `storage.AssetRepository`, `storage.UploadSessionRepository` | 迁回 `storage` 模块（实现 `JobHandler` 端口） |
| `ingestion` | `ingestion/ScheduledSyncService.java:3,5,6` | `catalog.CatalogRepository`（未使用可删）, `external.ExternalCatalogRepository`, `external.ExternalRepository` | 迁回 `external` 模块，只依赖 `ingestion.JobCreationService` |
| `integration` | `integration/IntegrationController.java:3,5,15` | `animation.AnimationRepository`, `catalog.CatalogRepository`, `storage.AssetRepository` | Controller 不直连仓储，下沉至 `ExportService`/`PublicationService` |
| `integration` | `integration/ExportService.java:3,14` | `catalog.CatalogRepository`, `storage.AssetRepository` | 改用 `CatalogService` 与 `storage` 公开查询 |
| `integration` | `integration/PublicationService.java:4` | `animation.AnimationRepository` | 改用 `AnimationService` 公开命令 |
| `retrieval` | `retrieval/SearchController.java:3` | `catalog.CatalogRepository`（未使用或改走 Service） | 清理 Controller 跨模块仓储引用 |
| `retrieval` | `retrieval/SearchService.java:3,4` | `animation.AnimationRepository`, `catalog.CatalogRepository` | 改用公开查询接口或记录只读例外 ADR |
| `retrieval` | `retrieval/IndexBuildHandler.java:3,13` | `catalog.CatalogRepository`, `storage.AssetRepository` | 改用公开只读导出/资产流接口 |
| `storage` | `storage/UploadService.java:8` | `ingestion.JobRepository` | 统一通过 `JobCreationService` 提交任务 |

### 2.4 超大类与 Controller 越层 SQL 清单

- **Controller 直接持有 `JdbcTemplate`（2 处）**：
  - `external/SeoController.java:167`（**1,405 行**）：集 SQL 查询、榜单聚合、HTML 预渲染、`llms.txt`、IndexNow 推送（自建 2 个 `HttpClient`）于一身。
  - `external/manga/MangaProgressController.java:24`（151 行）：Controller 直接读写 `external_manga_progress`。
- **全仓 Top 6 超大类（合计 6,028 行，占全仓 23.4%）**：
  1. `external/BangumiService.java`（**1,590 行**）：杂糅 HTTP 客户端、封面/横幅代理、标题相似度匹配、Infobox/`bangumi-data` 解析、日历与 `.ics`、按需/批量高清回填 6 类职责。
  2. `external/SeoController.java`（**1,405 行**）
  3. `external/CatalogRankingService.java`（**823 行**）：外部评分抓取 + 融合打分 + 地区分级 + 直写 3 张目录表。
  4. `external/RecommendationService.java`（**803 行**）
  5. `external/manga/MangaDiscoveryService.java`（**742 行**）：多源聚合 + 熔断 + 缓存 + 繁简归并。
  6. `external/manga/MangaCatalogSyncHandler.java`（**665 行**）

---

## 3. 数据库 Schema 与数据所有权矩阵（40 迁移 / 33 活跃业务表）

> 另含 Spring Session JDBC 自动管理的 `SPRING_SESSION` / `SPRING_SESSION_ATTRIBUTES`（`application.yml:26-28`）。

| 表名 | 创建迁移 | 当前写入方（模块/类） | 当前读取模块 | 归属判定与违例 |
| --- | --- | --- | --- | --- |
| `users` | `V2` | `identity(UserRepository)` | `identity`, `external` | 归属 `identity`（单写） |
| `api_tokens` | `V4` | `identity(ApiTokenRepository)` | `identity` | 归属 `identity`（单写） |
| `email_verification_codes` | `V37` | `identity(EmailVerificationRepository)` | `identity` | 归属 `identity`（单写） |
| `works` | `V2` | `catalog(CatalogRepository)`, **`external(CatalogItemWriter)`** | `catalog`, `animation`, `external`, `library`, `retrieval`, `storage` | ⚠️ **唯一跨模块多写违例**（`CatalogItemWriter.java:91` 直接 `UPDATE works SET description = ...`） |
| `chapters` | `V2` | `catalog(CatalogRepository)` | `catalog`, `animation`, `external`, `integration`, `library`, `retrieval`, `storage` | 归属 `catalog`（单写，跨模块只读较多需登记 ADR） |
| `chapter_revisions` | `V2` | `catalog(CatalogRepository)` | `catalog`, `animation`, `integration`, `retrieval`, `storage` | 归属 `catalog`（单写） |
| `pages` | `V2` | `catalog(CatalogRepository)` | `catalog`, `retrieval`, `storage` | 归属 `catalog`（单写） |
| `animations` | `V3` | `animation(AnimationRepository, AnimationService)` | `animation`, `catalog`, `library`, `retrieval` | 归属 `animation`（同模块两处写，应收口至 Repository） |
| `animation_revisions` | `V3` | `animation(AnimationRepository)` | `animation`, `catalog` | 归属 `animation`（单写） |
| `animation_sources` | `V3` | `animation(AnimationRepository)` | `animation`, `catalog` | 归属 `animation`（单写） |
| `watch_progress` | `V3` | `animation(AnimationRepository)` | `animation`, `library` | 归属 `animation`（V2.1 建议逻辑划入 `library`） |
| `favorites` | `V24` | `library(FavoriteRepository)` | `library`, `external` | 归属 `library`（单写） |
| `reading_progress` | `V2` | `library(LibraryRepository)` | `library`, `catalog` | 归属 `library`（单写） |
| `assets` | `V1` | `storage(AssetRepository)` | `storage`, `catalog` | 归属 `storage`（单写；缺 `rights_ref` 与派生表） |
| `upload_sessions` | `V1` | `storage(UploadSessionRepository)` | `storage` | 归属 `storage`（单写） |
| `jobs` | `V1` | `ingestion(JobRepository)` | `ingestion`, `catalog`, `external` | 归属 `ingestion`（单写） |
| `job_events` | `V1` | `ingestion(JobRepository)` | `ingestion` | 归属 `ingestion`（单写） |
| `job_event_sequences` | `V25` | `ingestion(JobRepository)` | — | 归属 `ingestion`（单写） |
| `outbox_events` | `V1` | `ingestion(OutboxRepository)` | `ingestion` | 归属 `ingestion`（强绑定 `job_id`，尚未支持通用领域事件） |
| `index_generations` | `V5` | `retrieval(RetrievalRepository)` | `retrieval` | 归属 `retrieval`（单写） |
| `search_chunks` | `V5` | `retrieval(RetrievalRepository)` | `retrieval` | 归属 `retrieval`（单写） |
| `search_documents` | `V28` | `retrieval(SearchDocumentRepository)` | `retrieval` | 归属 `retrieval`（单写，需手动全量 sync） |
| `external_sources` | `V7` | `external(ExternalRepository)` | `external` | 归属 `external/provider`（单写） |
| `external_episodes` | `V7` | `external(ExternalRepository)` | `external`, `catalog`, `library` | 归属 `external`（单写） |
| `external_catalog_items` | `V9` | `external(ExternalCatalogRepository, BangumiService, CatalogRankingService)` | `external`, `library`, `retrieval` | 同模块 3 处散落写，应收口至 Repository |
| `bangumi_subjects` | `V10` | `external(BangumiService, CatalogRankingService)` | `external`, `retrieval` | 同模块 2 处写，无独立 `BangumiRepository` |
| `external_watch_progress` | `V11` | `external(ExternalRepository)` | `external`, `library` | 归属 `external`（与 `catalog_watch_progress` / `watch_progress` 均承载观看进度） |
| `catalog_watch_progress` | `V24` | `external(ExternalRepository)` | `external`, `library` | 同上 |
| `danmaku` | `V12` | `external(DanmakuRepository)` | `external` | 归属 `external`（单写） |
| `external_manga_progress` | `V13` | `external(MangaProgressController)` | `external`, `library` | ⚠️ Controller 直接写入，无 Repository |
| `manga_source_rules` | `V15` | 仅 Flyway 迁移写入 | `external` | 只读配置表 |
| `manga_catalog_items` | `V27` | `external(MangaCatalogRepository, CatalogRankingService)` | `external`, `library`, `retrieval` | 同模块 2 处写，应收口至 `MangaCatalogRepository` |
| `manga_anime_catalog_links` | `V40` | `external(CatalogLinkRepository)` | `external` | 归属 `external`（单写，最新 V40 双向关联） |

**身份与 ID 兼容现状**：
- 站内作品/动画使用 `works.id` / `animations.id`（UUID）；外部番剧目录使用 `external_catalog_items.id`（UUID，物化后通过 `work_id` 关联 `works`）；外部漫画使用 `(source, source_item_id)` 与 `manga_catalog_items.id`（UUID）。
- 现有 URL 与收藏/历史接口（`/catalog/:id`、`/browse/:itemId`、`/works/:id`、`/manga-ext/:mangaId?source=...`）均深度依赖这些稳定 ID，符合 `BACKEND_MIGRATION.md` §3「保留现有稳定 ID、以增量关系扩展（如 V40 `manga_anime_catalog_links`）、禁止重写外键」原则。

---

## 4. API 契约、鉴权边界与客户端兼容清单

- **规模**：共 **22** 个 REST Controller、**141** 个 HTTP 端点（含 `ExternalMangaController` 的 1 个历史 410 桩 `/api/v1/external-manga/captured/{hash}/{ordinal}.png`）。
- **主要客户端**：
  1. Web 前端（`web/src/`，同源 Cookie Session + `XSRF-TOKEN` / `X-XSRF-TOKEN`，访客免登录浏览只读公开内容，私有页原地提示登录）；
  2. MangaWeaver CLI（`integration/`，3 个端点，Bearer `ms_...` API Token + scope 校验，豁免 CSRF）；
  3. 搜索引擎与 AI 爬虫（`SeoController`，`/robots.txt`、`/sitemap.xml`、`/llms.txt`、`/indexnow-key.txt`、`/api/v1/seo/render`）；
  4. 日历客户端（`GET /api/v1/calendar/ics` 公开与 `/api/v1/me/calendar/ics` 私有）。
- **安全与权限边界核实**（`identity/SecurityConfig.java:44-117`）：
  - 公开只读 GET/HEAD 与只读 POST（`/api/v1/search`、`/api/v1/search/documents`、`/api/v1/external-episodes/*/resolve`、`/api/v1/catalog-items/*/extra-lines`）放行访客，数据层以全零 `UUID` 强制仅返回 `PUBLIC + PUBLISHED`；
  - 未认证受保护接口统一返回 `401 UNAUTHENTICATED` JSON，已认证无权返回 `403 FORBIDDEN` JSON；
  - `ExternalController.java` 单文件承载 **37 个端点**（449 行），涵盖规则源、目录、剧集解析、Bangumi、弹幕、追更日历，建议后续与 Service 拆分同步瘦身，但**所有现有路径与响应字段必须 100% 保持兼容**。

---

## 5. 运行时资源、任务队列、缓存与并发隐患审计

| 维度 | 当前真实配置与实现 | 发现的隐患与缺口 |
| --- | --- | --- |
| **数据库连接池** | 未显式配置 `spring.datasource.hikari.*`，API 与 Worker 均使用 HikariCP 默认上限（10 连接/实例）；多实例时由部署者估算 | 缺按运行角色（API / Worker）显式预算与压测校准（V2.1 §8.1） |
| **任务队列与可靠执行** | `RabbitTopologyConfig.java` 定义 `mangashelf.jobs`、`mangashelf.jobs.dlx` 与 3+1 队列（`content.resolve` / `content.process` / `content.index` + `content.dlq`）；`prefetch=1`、manual ACK、Outbox 互斥租约 + Publisher Confirm + Worker `lease_token` Fencing + 单条独立事务恢复 | ① `JobDispatcher.java:79` 使用已标记 `forRemoval` 的 `confirm.isAck()`；② `ScheduledSyncService` 与 `BilibiliReaderService` 定时任务未做跨多实例显式互斥（`ScheduledSyncService` 靠时间窗幂等键去重）；③ 尚缺“大批量计算积压不拖慢交互解析”的混合负载对照实验 |
| **Outbox 与领域事件** | `outbox_events` 强依赖 `job_id NOT NULL REFERENCES jobs(id)`（`V1__m0_core.sql`） | 无法发布脱离 `jobs` 的领域事件（如 `WorkPublished`、`WorkUnpublished`、`ContentUnitPublished`） |
| **线程与执行器治理** | 未开启 `spring.threads.virtual.enabled`；共 5 处手工创建执行器 | ⚠️ **资源泄漏/停机隐患**：① `ingestion/JobEventsStream.java:37` 每次 SSE 请求新建 `Executors.newVirtualThreadPerTaskExecutor()` 不复用也不关闭；② `ingestion/JobExecutor.java:41`、`external/BangumiService.java:56`、`external/manga/MangaDiscoveryService.java:101` 缺 `@PreDestroy` 优雅停机；③ `SearchController.java:231`、`ExternalRepository.java:157` 在请求/循环中 `new ObjectMapper()` |
| **上游 HTTP 客户端** | 全仓 **15 处** 独立 `HttpClient.newBuilder()`，各自维护代理/超时/重试 | ⚠️ `external/manga/MangaCatalogSyncHandler.java:354,470` 在同步任务内动态新建 `HttpClient` 且未 `close()`，反复同步存在 SelectorManager 线程与句柄泄漏风险；同剧集串行锁等待未计入 `FastPlaybackResolver` 6s 总预算 |
| **多级缓存与锁** | L1：`config/HotspotCache.java`（有界 256 条 + SingleFlight + Micrometer）；L2：`config/SharedCacheHelper.java`（Redis，异常降级） | ⚠️ ① 另有 **10 处手写 `ConcurrentHashMap` 缓存**（如 `MangaRuleEngine.detailCache`、`BOOTSTRAP_CACHE`、`MangaSectionsService.cache`、`MangaBrowserResolveService.cache`、`BangumiService.onDemandNegative`、`MangaDiscoveryService.cache` 等），部分缺少容量上限；② `SharedCacheHelper.java:80-86` 的 `unlock(key, token)` 未校验 `token` 即直接 `redis.delete(key)`，锁超时后可能误删其他持有者的锁；③ 缺写提交后向全 API 实例广播失效 L1 的机制 |
| **可观测性与治理依赖** | Micrometer + Prometheus + Grafana + `RequestObservabilityFilter` MDC（`request_id`/`user_id`） | 缺 OpenTelemetry 分布式追踪、Resilience4j、ArchUnit/Spring Modulith 与前端 RUM 指标 |

---

## 6. 与 Backend V2.1 目标差异总表

| V2.1 章节 / 能力 | 分类 | 现有代码证据 | 真实缺口 |
| --- | --- | --- | --- |
| §2 / 迁移 §9 Wave 0 审计 | ✅ 已有且满足 | 本文件 `docs/BACKEND_AUDIT.md` | — |
| §4.1–4.3 模块边界与 ArchUnit | ❌ **缺失** | 见 §2.2 / §2.3（4 组 2-节点循环、26 处跨模块 Repo、2 处 Controller 裸 SQL） | 引入 ArchUnit 基线门禁、解循环、消除唯一跨模块写 `works`、建 `docs/adr/` |
| §5 Provider 防腐层与隔离 | 🟡 **已有但需增强** | `FastPlaybackResolver`、`MangaDiscoveryService.SourceCircuit`、部分 `Semaphore` | 统一 `HttpClient` 工厂/超时/有界缓存、修复 `MangaCatalogSyncHandler` 泄漏、串行锁纳入 6s 预算、隔离对照实验 |
| §6 Worker 分层调度与可靠执行 | 🟡 **已有但需增强** | `RabbitTopologyConfig` 3+1 队列、Outbox/Lease/Fencing/DLQ、`OutboxReliabilityIT`/`WorkerLeaseFencingIT` | 修复 `isAck()` 过时 API、补齐混合负载隔离压测与按角色队列配额 |
| §7 Java 25 虚拟线程与资源治理 | ❌ **缺失** | 未配置 `spring.threads.virtual.enabled`；存在未关闭执行器与 `HttpClient` | 先清理资源泄漏，再做平台线程 / 虚拟线程 / 虚拟线程+限流三组对照 |
| §8 连接池隔离与轻量 CQRS | ❌ **缺失** | HikariCP 未分角色预算；V29 索引 + `HotspotCache` 满足当前单机热点 | 按多实例压测需要配置角色连接池，实测出现慢聚合时再引入异步读模型 |
| §9 / §13.3 通用领域事件 | ❌ **缺失** | `outbox_events` 仅绑定 `job_id` | 扩展领域事件信封与消费者去重，驱动搜索增量投影、缓存广播失效与追更通知 |
| §10 多级缓存跨实例一致 | 🟡 **已有但需增强** | `HotspotCache`（L1）+ `SharedCacheHelper`（L2 Redis） | 修 `SharedCacheHelper.unlock` token 校验；补写后跨实例广播失效与陈旧窗口实测 |
| §11 可观测性与媒体数据面 | 🟡 **已有但需增强** | Prometheus/Grafana/MDC、S3 直连/Range 206/ETag 304（`audit-and-measure-media-delivery.md`） | 补 OpenTelemetry 跨异步链路追踪与前端 RUM |
| §13.1 统一内容身份与关系 | 🟡 **已有但需增强** | V39 物化兼容、V40 `manga_anime_catalog_links` 双向关联 | 通用 `WorkRelation`（续作/外传）、统一 `SourceMapping` 置信度与管理端批量审核 |
| §13.2 媒体契约与权利/派生 | 🟡 **已有但需增强** | `assets`/`upload_sessions`、详情/播放/搜索实时下架过滤 | 补 `rights_ref`、派生资源谱系表与下架后延迟 GC |
| §14.2 中文搜索与索引（阶段 B） | ✅ **已有且满足**（留 1 项增强） | `multilingual-e5-small`、`VectorGate`、IDF 重排、26 中文留出 `6/6` & `0/4`、80 test `MRR 1.000`、`excludeTerms` 与前端接入 | 后续由领域事件驱动增量投影替代手动全量 sync |
| §14.5 追更与持久化通知 | 🟡 **已有但需增强** | 按需 `CatchUp` + 已看完 + 个人 `.ics`（T07） | 由 Wave 2 领域事件驱动的持久化站内通知与去重 |
| §14.1 / §14.3 / §14.4 / §14.6（行为/推荐/互动/AI 试点/创作审核） | ⏭️ **按产品阶段引入（当前不需要）** | 已有冷启动推荐、RapidOCR、M3 MangaWeaver CLI 协议 | 严格遵循“随批准功能落地、不预建平台”原则，待阶段 B/C/D/E 逐一立项 |

---

## 7. 首个最小可验证纵向切片方案（Wave 1-A PR）

遵循 `BACKEND_MIGRATION.md` §1 & §3「小步、零停机、零数据库 DDL、独立验收、独立回滚」，建议首个独立 PR 聚焦 **Wave 1-A：架构护栏 + 消除唯一跨模块写违例与明确资源泄漏**，为后续 Wave 1-B（拆上帝类）与 Wave 2（Provider 治理 + 通用领域事件）扫清根基。

### 7.1 修改范围（单一内聚 PR）
1. **建立 ArchUnit 架构测试与历史基线（CI 强制拦截新增违例）**
   - `server/pom.xml` 引入与 Java 25 兼容的 `archunit-junit5`（`test` scope）。
   - 新增 `server/src/test/java/com/mangashelf/ArchitectureRulesTest.java`：
     - 硬性规则（立即生效，0 例外）：① 禁止除 `catalog` 外的模块向 `works` 执行写入；② 禁止任何新 Controller 注入 `JdbcTemplate`（既有 `SeoController`/`MangaProgressController` 列入冻结清单待 Wave 1-B 清除）；③ 禁止 `catalog`/`storage`/`external` 与 `ingestion` 产生新的双向依赖。
     - 冻结基线（`FreezingArchRule`）：冻结当前剩余跨模块 `Repository` 引用，确保不再增长、每修掉一条自动收紧。
   - 新增 `docs/adr/ADR-001-modular-monolith-and-ownership.md` 记录模块所有权与跨模块只读例外原则。
2. **消除唯一跨模块写违例 + 解开 3 组 `ingestion` 循环依赖**
   - `catalog/CatalogService.java` 暴露公开方法 `updateWorkDescriptionIfBlank(UUID workId, String description)`，`external/CatalogItemWriter.java:91` 改为调用该方法，彻底消除 `external` 直接 `UPDATE works`。
   - 清理 `ingestion/ScheduledSyncService.java:3` 未使用的 `CatalogRepository` import，并将 `VerifyJobHandler` 归位 `storage`、`ChapterParseHandler` 归位 `catalog`、`ScheduledSyncService` 归位 `external`（均继续通过 Spring `JobHandler` 列表自动注册，零行为变更），一次性消除 `catalog <-> ingestion`、`storage <-> ingestion`、`external <-> ingestion` 三组双向循环与两组 3-节点循环！
3. **修复本轮审计确认的 5 处低风险资源/安全缺陷**
   - `ingestion/JobEventsStream.java:37`：改用类级共享虚拟线程执行器 + `@PreDestroy` 优雅关闭，消除每次 SSE 泄漏执行器。
   - `external/manga/MangaCatalogSyncHandler.java:354,470`：复用持久化 `HttpClient`（按需建一次并 `@PreDestroy` 关闭），消除同步期间线程/句柄泄漏。
   - `ingestion/JobExecutor.java`、`external/BangumiService.java`、`external/manga/MangaDiscoveryService.java`：为自建线程池补充 `@PreDestroy` 关闭钩子。
   - `config/SharedCacheHelper.java:80-86`：`unlock(key, token)` 改为 Lua CAS 脚本（仅值等于 `token` 时删除），防止锁过期误删。
   - `retrieval/SearchController.java:231`、`external/ExternalRepository.java:157` 复用注入的 `ObjectMapper`；`ingestion/JobDispatcher.java:79` 替换过时的 `confirm.isAck()` 消除编译警告。

### 7.2 测试与验收门槛
- **架构测试**：`ArchitectureRulesTest` 通过，实测模块循环依赖从 `4 组 2-cycle + 2 组 3-cycle` 降至仅余 `config <-> identity`（留待独立整理），`works` 跨模块多写违例降至 **0**。
- **行为回归**：全量 `server/mvnw -f server/pom.xml -B test`（全部 125+ 项，含 `OutboxReliabilityIT`、`WorkerLeaseFencingIT`、`HybridSearchBenchmarkIT`）全部通过；新增 `SharedCacheHelperTest` 验证 CAS 锁防误删。
- **编译健康度**：`JobDispatcher` `isAck()` 过时警告归零。
- **API 与数据兼容**：0 个 Flyway 迁移，0 个 HTTP 路径或响应字段变动，前端与 MangaWeaver CLI 零影响。

### 7.3 回滚方案
- 本 PR 不含任何数据库 DDL、对象存储路径或外部 API 变更；如出现任何回归，直接 `git revert <commit>` 并重新构建发布镜像即可秒级无损回滚。

---

## 8. 后续波次接续路线（供确认）

完成 **Wave 1-A** 后，推荐按以下顺序逐个独立 OpenSpec 变更推进：
1. **Wave 1-B**：拆解 `SeoController`（1,405 行）、`MangaProgressController` 与 `BangumiService`（1,590 行），在 ArchUnit 中移除最后两项 Controller 裸 `JdbcTemplate` 豁免。
2. **Wave 2-A**：统一 `ExternalHttpClients` 与有界缓存、引入 Resilience4j（超时/舱壁/熔断）、将同剧集串行锁等待纳入 6s 总预算，并跑通本地 stub 故障隔离对照实验。
3. **Wave 2-B**：扩展 Outbox 通用领域事件信封与消费者去重，以 **「发布/更新事件 → 搜索索引增量投影 + 多实例缓存广播失效 + 持久化站内追更通知」** 作为第一个完整事件驱动纵向切片。
4. **横向实验（按压测触发）**：Java 25 虚拟线程对照、HikariCP 按角色连接池预算与 OpenTelemetry 链路追踪。
