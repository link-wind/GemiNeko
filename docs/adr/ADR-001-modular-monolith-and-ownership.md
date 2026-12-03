# ADR-001：保留模块化单体与模块数据所有权约束

- 日期：2026-12-02
- 状态：已采纳（Wave 1-A 起生效）
- 依据：`docs/DESIGN.md` 第 6 节、`docs/BACKEND_AUDIT.md`、Backend V2.1 §4 & §18

## 背景

Wave 0 源码审计（基线 `6533126`）显示当前后端采用单一 Java 工程、两种运行角色（`api` / `worker`），包含 161 个 Java 文件、33 张业务表。随着外部源同步、搜索与推荐快速演进，代码已出现 4 组模块双向循环依赖、26 处跨模块直连内部 `Repository`、2 处 Controller 直接注入 `JdbcTemplate`，以及 1 处跨模块写入违例（`external.CatalogItemWriter` 直写 `catalog` 拥有的 `works` 表）。如不先建立自动化边界护栏，后续演进将加剧耦合与重构风险。

## 备选方案

1. **直接按业务域拆分为多微服务**：运维、分布式事务与发布复杂度陡增，当前无独立扩缩容证据，违反 `DESIGN.md` 第 6 节与 Backend V2.1 原则。
2. **仅靠人工代码评审约束边界**：在高频迭代中易回流，难以守住历史基线。
3. **保留模块化单体 + ArchUnit 自动化门禁 + 渐进收敛**（采纳）：复用现有包结构，优先消除循环依赖与跨模块写入，对历史遗留的跨模块只读/仓储引用建立冻结清单，禁止新增违例并随后续波次逐项清除。

## 决策

1. **单一写所有者**：每张业务表仅归属一个业务模块负责写入（如 `works`/`chapters`/`chapter_revisions`/`pages` 仅由 `catalog` 写入；`assets`/`upload_sessions` 仅由 `storage` 写入；`jobs`/`outbox_events` 仅由 `ingestion` 写入）。跨模块写操作必须调用所有者暴露的公开 Service 命令。
2. **`ingestion` 作为纯下游能力层**：具体业务任务处理器（如 `VerifyJobHandler`、`ChapterParseHandler`）与业务定时触发器（如 `ScheduledSyncService`）归位所属业务模块，通过 `JobHandler` 端口与 `JobCreationService` 接入，`ingestion` 不得反向依赖任何业务域。
3. **Controller 薄路由原则**：禁止新增 Controller 直接注入 `JdbcTemplate` 或跨模块 `Repository`；历史遗留的 `SeoController`、`MangaProgressController`、`IntegrationController`、`SearchController` 登记在 `ArchitectureRulesTest` 冻结清单中，在 Wave 1-B 拆解后移除豁免。
4. **跨模块只读查询例外**：在引入异步读模型（Wave 2/3）前，允许 `library`、`retrieval` 等查询聚合模块对权威表执行只读 `SELECT`/`JOIN`（例如 `SearchDocumentRepository` 对 `works`/`animations` 的实时权限前置过滤），但严禁在只读例外中产生任何写入，且所有跨模块 `Repository` 引用须记录在 `ArchitectureRulesTest` 基线清单中受控缩减。

## 取舍与风险

- **收益**：零运行时网络开销、同库强一致事务边界清晰、CI 自动拦截架构退化。
- **代价**：历史 20 余处跨模块只读 `Repository` 无法在一个 PR 中全部消除，需要借助冻结清单分波次收口。

## 验证与重新评估条件

- **验证**：`ArchitectureRulesTest` 在每次 `mvnw test` 与 GitHub Actions CI 中自动执行；Wave 1-A 合并后确认 `ingestion` 零业务域反向依赖、`works` 跨模块多写为 0。
- **重新评估条件**：当单一模块（如 Provider 抓取、Search 索引或计算型 Worker）出现明确的独立资源/团队扩缩容瓶颈，且单体隔离手段（队列分组、连接池隔离、Bulkhead）实测不足时，再单独起草服务化 ADR。

## 演进记录（2026-12-02 · Wave 1-B / Wave 1-C）

- **Wave 1-B**：清零全部 Controller 裸 `JdbcTemplate` 豁免（`MangaProgressController`、`SeoController` 下沉至 `MangaProgressRepository`、`SeoRepository` + `SeoRenderService`），拆解 `BangumiService` 并将 `bangumi_subjects` SQL 收口至 `BangumiRepository`。
- **Wave 1-C**：通过 `config.RequestPrincipal` 解耦最后一组 `config <-> identity` 循环，并将剩余 16 处跨模块 `Repository` 引用全部收口至 `JobCreationService`、`AssetAccessService`、`CatalogService`、`AnimationService`。至此 `ArchitectureRulesTest` 达成 **零模块循环（严格 10 模块 DAG）、零跨模块 Repository、零 Controller 裸 JdbcTemplate、零跨模块写表** 的全量零例外硬门禁。

## 演进记录（2026-12-03 · Wave 4-A / Wave 4-B）

- **Wave 4-A（`unify-external-http-clients-and-resilience`）**：
  - 在 `config` 引入统一工厂 `ExternalHttpClients`（按规格缓存复用、规范化代理校验与 Docker 环回改写、凭据脱敏日志与 `@PreDestroy` 优雅关闭），收口全仓 17 处散落的 `HttpClient.newBuilder()`；
  - 升级 `ProviderResilienceGuard`（HTTP 状态感知 `executeHttp`、单调 `epoch` 防迟到响应污染、`HALF_OPEN` `Error` 探针位兜底释放、在线 `live` 与后台 `sync:*` 断路桶严格隔离）；
  - `ArchitectureRulesTest` 新增第 8 条门禁 `onlyExternalHttpClientsMayCreateHttpClients`（同时拦截直接调用与 `::` 方法引用）。
- **Wave 4-B（`decompose-external-modules-and-seo`）**：
  - 保留其余 9 个健康顶层模块（`identity`/`catalog`/`library`/`animation`/`storage`/`ingestion`/`retrieval`/`integration`/`config`）零改动，仅对膨胀的 `external` 做外科手术式拆解；
  - 将零耦合的 `SeoController`、`SeoRenderService`、`SeoRepository` 独立为第 11 个顶层模块 `com.mangashelf.seo`；
  - 将 `com.mangashelf.external`（68 类）拆解为严格单向四子包 DAG：`discovery`(9) → `{anime(24), manga(7), provider(28)}`、`anime` → `provider`、`manga` → `provider`，`anime` 与 `manga` 零互引，`external` 根包生产类清零；通过 `external.provider.CatalogScoreRecomputer` 回调端口（由 `discovery.CatalogRankingService` 实现）消除同步任务对 `discovery` 的反向依赖；
  - 将原 449 行、37 端点的 `ExternalController` 拆分为 5 个单职责 Controller（`ExternalSourceController`、`ExternalPlaybackController`、`ExternalCatalogController`、`BangumiController`、`CatalogRankingController`），并新增 `ExternalControllerRoutesContractTest` 锁定全部 37 条 `(HTTP method, path)` 路由与类注解、鉴权分组（21 条 `@AuthUser` / 16 条公开或 `@OptionalAuthUser`），以及 `/api/v1/admin/anime-hd-enrich` 的 `banners`/`catalog` 查询参数名与 `/api/v1/calendar/ics` 的 `text/calendar` 声明；
  - `ArchitectureRulesTest` 扩至 **10/10 零例外硬门禁**（补充 `config`/`ingestion` 禁反调 `seo`、规则 #9 `seo` 与 `external` 零互引、规则 #10 `external` 根包清零与四子包单向分层 DAG），全仓共 **11 个顶层模块、192 个生产类**。
