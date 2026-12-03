# Design: Wave 4-C 架构图、ADR-001 与分布式演进文档对齐

## 1. 事实基线（2026-12-03 实测）

所有更新严格锚定代码库与实测记录，不引入任何未经测量的性能承诺或未落地的假设：
- **代码结构**：Java 25 (`25.0.5`) / Spring Boot `4.1.2` / Spring AI `2.0.2` / AWS SDK `2.39.6` / ArchUnit `1.4.2`；共 **192 个生产 Java 类**（1 个根启动类 + **11 个顶层模块**严格 DAG：`identity` 25、`ingestion` 22、`config` 19、`library` 12、`catalog` 11、`retrieval` 11、`storage` 10、`animation` 7、`integration` 3、`seo` 3、`external` 68）；
- **`external` 四子包单向分层 DAG**：`discovery`(9) → `{anime(24), manga(7), provider(28)}`、`anime` → `provider`、`manga` → `provider`、`anime` 与 `manga` 零互引、`external` 根包生产类为 `0`；同步任务通过 `external.provider.CatalogScoreRecomputer` 回调评分重算；
- **ArchUnit 10/10 零例外硬门禁**：`config` 与 `ingestion` 禁反调业务模块（含 `seo`）、`CatalogItemWriter` / 全仓 Controller / `BangumiService` 零裸 `JdbcTemplate`、零跨模块 `Repository`、11 顶层模块零循环、全仓仅 `ExternalHttpClients` 可创建 `HttpClient`、`seo` 与 `external` 零双向依赖、`external` 根包清零且四子包严格分层 DAG；
- **运行角色与隔离**：单一 JAR 两种角色：`api`（HikariCP 默认 `max=16 / min-idle=4 / timeout=3000ms`）与 `worker`（`max=8 / min-idle=2 / timeout=10000ms`，禁 Flyway）；`JobDispatcher` 与 `LeaseRecoveryScanner` 为双角色共享定时组件，`JobConsumer` / `JobExecutor` / `SearchDocumentEventConsumer` / `NotificationEventConsumer` / `ScheduledSyncService` 标注 `@Profile("worker")`，`HotspotCacheInvalidationListener` 标注 `@Profile("api")`；Spring Boot 虚拟线程总开关（`spring.threads.virtual.enabled` / `MANGASHELF_VIRTUAL_THREADS_ENABLED`）默认关闭（`false`），配合 `ProviderResilienceGuard` 与有界连接池可按需开启（注：`JobEventsStream` SSE 与多源发现等局部组件已显式使用虚拟线程执行器）；
- **基础设施拓扑**：PostgreSQL 18（`pgvector/pgvector:pg18`，Flyway V1–V42，业务事实唯一来源，含 `jobs`、`outbox_events`、`user_notifications`、`consumed_domain_events`、`search_documents`）、RabbitMQ 4（`rabbitmq:4-management`：直连交换机 `mangashelf.jobs` 路由至持久队列 `content.resolve`/`content.process`/`content.index`；死信交换机 `mangashelf.jobs.dlx` 路由至死信队列 `content.dlq`；主题交换机 `mangashelf.events` 按事件模式路由至持久队列 `domain.search.sync`（绑定 `catalog.#`/`animation.#`/`external.#`）与 `domain.notifications`（绑定 `external.anime_catalog.episodes_updated`/`catalog.chapter.published`/`catalog.work.published`），并通过路由键 `cache.invalidate` 广播至各 API 实例的匿名队列）、Redis 7（`redis:7-alpine`，可选 256MB `allkeys-lru`，承担共享元数据缓存、代理限流计数与定时同步三态互斥锁，故障显式降级）、SeaweedFS 3.96（S3 兼容私有桶，短期签名直传/直读 + Range / 304）、固定 Python/FFmpeg 子进程（`python -m processing.run --task <task.json>`；清理继承环境，严禁持有 DB、S3 管理员或 MangaShelf 站内用户会话凭据；注：拷贝漫画等受限第三方浏览器源当前仍可由 API 进程触发且通过任务参数传入第三方站点 Cookie / `storage_state`，作为已知待收口边界在文档中显式说明）；
- **自动化验证基线**：Java 25 全量测试 **218/218 通过**（含 PG 18 + RabbitMQ 4 容器 IT、ArchUnit 10/10、37 端点路由契约测试），Python 单测 **4/4 通过**，Web 构建通过，`openspec validate --all --strict` 全部通过。

## 2. 四项文档变更方案

1. **`docs/architecture.drawio` & `docs/architecture.png`**：
   - 使用四层结构（客户端与爬虫入口 → Java 共享工程 11 模块分层与 API 入口层 + `external` 四子包完整 5 条依赖边 DAG + 基础设施护栏 → 四大基础设施 → Java Worker 角色运行态 + Python/FFmpeg 子进程）加右侧外部内容源节点（区分 Java HTTP 经 `ExternalHttpClients` / `ProviderResilienceGuard` 隔离与浏览器解析源走 Playwright 的例外）；
   - 保持原图清淡蓝/绿/琥珀色系与 `PingFang SC` 字体，留足留白与正交走线，通过 `/opt/homebrew/bin/drawio -x -f png -s 1.5 -b 24 --crop` 导出并人工视觉核验无裁切、无文字重叠。
2. **`docs/adr/ADR-001-modular-monolith-and-ownership.md`**：
   - 保持 2026-12-02 历史决策与 Wave 1-B/1-C 段落原貌，追加 `## 演进记录（2026-12-03 · Wave 4-A / Wave 4-B）`。
3. **`docs/distributed-evolution.md`**：
   - 更新顶部状态为「部分已落地（第一阶段单机多实例与 Wave 1–4 后端架构治理已完成；跨机部署与基础设施高可用仍为规划，未实测）」；
   - 保留第 1–10 节历史草案与 2026-11-12/13 核验注记，追加第 11 节《2026-12-03 现状对齐：已落地能力与未实施边界》，逐项区分「已实现并实测」与「仍为规划/未实测」，并给出第 8 节部分迁移类的现行包路径对照表。
4. **`README.md`**：
   - 补齐 `ADR-001`、`ADR-002`、`distributed-evolution.md` 索引；
   - 技术形态表对齐 `Spring Boot 4.1.2`、`Redis 7（可选）`、`SeaweedFS（S3 兼容）`、`ArchUnit 10 条门禁`；
   - 里程碑表增补 Wave 1–3 与 Wave 4 行，复现命令与验证报告索引对齐至 218 项测试与最新报告路径。

## 3. 验证策略

1. `drawio` CLI 导出 `docs/architecture.png` 后直接视觉读图核验排版、清晰度、字体与箭头无重叠；
2. 校验文档内所有相对文件路径链接均指向真实存在的文件；
3. 委派 Codex（`gpt-6.2-astra` / `high`）执行独立只读事实二审，交叉比对代码、配置与 4 份目标文档；
4. 跑通 `openspec validate --all --strict --no-interactive`，补充 `docs/validation/align-architecture-diagrams-and-docs.md` 并归档提交。

## 4. 2026-12-03/04 Codex 独立只读二审与闭环记录

- **第一轮 Codex（`gpt-6.2-astra` / `high`）只读事实二审**：指出 0 Critical、6 Major、5 Minor、1 Nit，全部修复：
  1. 明确标注外部漫画浏览器源（拷贝漫画搜索与受限章节页图）仍可在 API 进程直接触发 Python/Playwright 子进程；
  2. 准确区分 MangaShelf 站内凭据隔离（`PythonTaskRunner` 清空继承环境，严禁 DB/S3 管理员/站内会话凭据）与受限第三方浏览器源通过任务参数传递站点 Cookie / `storage_state` 的现状差异；
  3. 区分双角色共享定时组件（`JobDispatcher`、`LeaseRecoveryScanner`）与 `@Profile("worker")` / `@Profile("api")` 专属组件，将 192 个生产类归属标注至共享工程层；
  4. 补齐 `external` 四子包中央通道 `discovery → provider` 直连边（共 5 条边）与顶层模块分层 DAG 边及说明；
  5. 修正物理表名 `user_notifications`（V42）与 `consumed_domain_events`（V41）；
  6. 明确区分 RabbitMQ 4 交换机（`mangashelf.jobs`、`mangashelf.events`）、持久队列（`content.resolve`/`process`/`index`、`domain.search.sync`、`domain.notifications`）、路由键（`cache.invalidate` → 各 API 匿名队列）与死信拓扑（`DLX mangashelf.jobs.dlx` → `Q content.dlq`）；
  7. 修正导出参数 `-s 1.5 -b 24 --crop`、`ADR-001` 路由契约断言边界、虚拟线程开关与局部执行器说明、`Shelf.tsx → Me.tsx` 映射、`README.md` ADR 明确路径、`compose.yaml` / `deploy/compose.multi.yaml` / `--scale worker=2` 说明与尾行空行。
- **第二轮 Codex（`gpt-6.2-astra` / `high`）只读复核**：确认前序全部项关闭（含导出 PNG 逐字节一致），并补充指出 1 Major + 3 Minor，已全部修复并重新导出目检：
  1. 将 `ExternalHttpClients` 与 `ProviderResilienceGuard` 覆盖声明精确限定到外部源 Java HTTP 调用，并标明 Python/Playwright 浏览器路径例外；
  2. 将第二层泳道标题明确标为「Java 共享工程与 API 入口层」；
  3. 上移边 `201`（`CatalogService / identity`）与边 `204`（`config`）标签偏移，完整露出左向箭头；
  4. 将 `external.anime` Controller 数量修正为 `5 Controller`（拆分 4 个 + `EpisodeProgressController`）。
