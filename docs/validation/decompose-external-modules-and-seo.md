# Wave 4-B 验证记录：独立 SEO 模块与 external 四子包分层拆解

- **验证日期**：2026-12-03
- **关联 OpenSpec**：`decompose-external-modules-and-seo`
- **环境**：macOS / OpenJDK `25.0.5.0.3` / Spring Boot `4.1.2` / PostgreSQL 18 (`pgvector/pgvector:pg18`) / RabbitMQ 4 (`rabbitmq:4-management`)

---

## 1. 验证命令与结果汇总

| 检查项 | 命令 | 实测结果 |
| --- | --- | --- |
| `external` 根包清零核查 | `find server/src/main/java/com/mangashelf/external -maxdepth 1 -name "*.java" \| wc -l` | **`0`**（68 个类全部归位至 4 个单向子包） |
| 其余 9 个健康顶层模块零改动核查 | `git diff --stat HEAD -- server/src/main/java/com/mangashelf/{identity,catalog,library,animation,storage,ingestion,retrieval,integration,config}` | **0 行改动** |
| Java 25 全量后端测试（含容器 IT） | `DOCKER_CONFIG=<tmp> JAVA_HOME=<jdk25> server/mvnw -f server/pom.xml test` | **218/218 通过**（0 失败、0 错误、0 跳过，耗时 `01:24 min`） |
| ArchUnit 架构门禁 | `ArchitectureRulesTest`（扩展至 10 条规则） | **10/10 通过**（零例外） |
| 37 端点路由零回归契约 | `ExternalControllerRoutesContractTest` | **通过**（37/37 路由、鉴权注解、查询参数名与媒体类型精确一致） |
| 前端类型检查与生产构建 | `npm --prefix web run build` | **通过**（`tsc -b && vite build`，耗时 `2.02s`） |
| Python 固定任务与快解单测 | `python3 -m unittest discover -s processing/tests -v` | **4/4 通过**（`0.528s`） |
| OpenSpec 严格校验 | `openspec validate --all --strict --no-interactive` | **通过** |

---

## 2. 结构变化与模块盘点（共 192 个生产 Java 类）

| 顶层模块 / 子包 | 生产类数 | 职责与依赖边界 |
| --- | ---: | --- |
| `com.mangashelf.seo`（新增独立模块） | 3 | `SeoController`、`SeoRenderService`、`SeoRepository`；与 `external` 零互引 |
| `com.mangashelf.external.provider` | 28 | 上游协议客户端/规则引擎/解码器/缓存/纯工具 + `CatalogScoreRecomputer` 回调端口；禁止依赖 `anime`/`manga`/`discovery` |
| `com.mangashelf.external.anime` | 24 | 外部番剧源、目录/剧集/播放/弹幕、Bangumi 日历与定时同步；仅可向下依赖 `provider` |
| `com.mangashelf.external.manga` | 7 | 外部漫画目录、进度、源统一入口与同步；仅可向下依赖 `provider`，与 `anime` 零依赖 |
| `com.mangashelf.external.discovery` | 9 | 评分榜（`CatalogRankingService` 实现 `CatalogScoreRecomputer`）、推荐、多源发现与跨源关联；向下聚合 `anime`/`manga`/`provider` |
| 其余 9 个顶层模块 + 根启动类 | 121 | `identity`(25) / `ingestion`(22) / `config`(19) / `library`(12) / `catalog`(11) / `retrieval`(11) / `storage`(10) / `animation`(7) / `integration`(3) / 根类(1)，均零改动 |

原 449 行、37 端点的 `ExternalController` 拆解为 5 个聚焦 Controller + 1 个复用响应辅助类：
- `external.anime.ExternalSourceController`（129 行，11 端点）
- `external.anime.ExternalPlaybackController`（67 行，4 端点）
- `external.anime.ExternalCatalogController`（121 行，10 端点）
- `external.anime.BangumiController`（137 行，9 端点）
- `external.discovery.CatalogRankingController`（56 行，3 端点）
- `external.anime.CoverResponseSupport`（50 行，统一封面/横幅 ETag 与 `Cache-Control` 响应）

---

## 3. 独立只读二审与关键验证场景

1. **ArchUnit 10/10 硬门禁（`ArchitectureRulesTest`）**：
   - 新增规则 #9 `seoAndExternalMustNotDependOnEachOther`（精确前缀 `com.mangashelf.seo..` 与 `com.mangashelf.external..` 零双向依赖）；
   - 新增规则 #10 `externalSubpackagesMustFormStrictLayerDag`（`external` 根包零直属生产类；`provider` 零向上依赖；`anime` 与 `manga` 互不依赖且禁依赖 `discovery`）；
   - 既有规则 `configMustNotDependOnOtherModules` 与 `ingestionMustNotDependOnBusinessModules` 补充覆盖 `..seo..`。
2. **HTTP 契约与 Spring 上下文零回归**：
   - `ExternalControllerRoutesContractTest` 扫描 5 个拆分 Controller，锁定全部 37 条 `(HTTP method, path)` 映射、类注解（`@RestController` / `@Validated` / 非 `@Profile("worker")`）、精确 `@AuthUser`（21 条）与公开/`@OptionalAuthUser`（16 条）分布、`/api/v1/admin/anime-hd-enrich` 的 `?banners` 与 `?catalog` 查询参数名，以及 `/api/v1/calendar/ics` 的 `text/calendar; charset=utf-8` 声明；
   - `CatalogSyncHandler` 与 `MangaCatalogSyncHandler` 经由 `CatalogScoreRecomputer` 必填构造注入在真实 `api` / `worker` Spring 容器与单测中均验证通过，同步成功后精确回调 `recomputeAnimeScores()` / `recomputeMangaScores()`。
3. **独立只读二审（Gemini 4 Neon `xhigh`）**：
   - 结论为 0 Critical、0 Major、3 Minor、5 Nit；全部 Minor（必填 `CatalogScoreRecomputer` 注入与回调单测、契约测试加固、`@Override` 注解）与 Nit（import 排序、精确包前缀、文档计数、清理 `.DS_Store`）已逐项修复并重新跑通全量 218 项测试。

---

## 4. 已知限制

- 本波为纯结构拆解与依赖分层收敛，不包含新业务功能或架构图文档刷新；系统架构图、`ADR-001` 演进补充与 `docs/distributed-evolution.md` 现状对齐按计划在 Wave 4-C 单独完成。
