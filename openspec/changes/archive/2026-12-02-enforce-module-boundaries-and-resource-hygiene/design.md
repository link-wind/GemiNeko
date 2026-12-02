## Context

详见 `proposal.md` 与 Wave 0 审计报告 [docs/BACKEND_AUDIT.md](../../../docs/BACKEND_AUDIT.md) §2、§3、§5、§7。本变更作为 Backend V2.1 增量迁移的第一个纵向架构切片（Wave 1-A），在不触碰数据库 schema 和外部接口的前提下建立 ArchUnit 门禁、消除唯一跨模块写违例与 3 组 `ingestion` 循环依赖，并根治审计确认的运行时资源泄漏与分布式锁缺陷。

## Goals / Non-Goals

**Goals:**
- 通过 ArchUnit 在 `mvnw test`（含 GitHub Actions CI）中强制校验模块边界，使新增违规在 PR 阶段直接失败。
- 将模块循环依赖从 `4 组 2-cycle + 2 组 3-cycle` 收敛至仅余 `config <-> identity`（待后续独立处理），将跨模块多写业务表数量降至 `0`。
- 根治 `JobEventsStream`、`MangaCatalogSyncHandler`、`SharedCacheHelper.unlock`、自建线程池缺 `@PreDestroy`、`new ObjectMapper()` 及 `confirm.isAck()` 过时 API 警告。
- 建立首份架构决策记录 `docs/adr/ADR-001-modular-monolith-and-ownership.md`。

**Non-Goals:**
- 本轮不拆解 `SeoController`（1,405 行）或 `BangumiService`（1,590 行）——留待 Wave 1-B 独立 PR。
- 本轮不改造 `outbox_events` 表结构或引入 Resilience4j / OpenTelemetry ——留待 Wave 2。
- 本轮不重命名顶层 Java 包目录（延续 `BACKEND_V2.md` §4「复用现有包名、不提前建空目录」）。

## Decisions

### D1：三个 Handler / Scheduler 按领域归位，消除 `ingestion` 全部循环依赖
- 现状：`ingestion` 作为共享任务能力层，却承载了 3 个依赖具体业务表的类（`VerifyJobHandler` 依赖 `storage`、`ChapterParseHandler` 依赖 `catalog`、`ScheduledSyncService` 依赖 `external`），导致 `ingestion` 与 3 个核心域全部形成双向循环。
- 决策：
  - `VerifyJobHandler` 迁至 `com.mangashelf.storage`；
  - `ChapterParseHandler` 迁至 `com.mangashelf.catalog`；
  - `ScheduledSyncService` 迁至 `com.mangashelf.external`（同时移除其未使用的 `CatalogRepository` import）。
- 影响：三者均为 Spring `@Component`，继续通过 `List<JobHandler>` / `@Scheduled` 自动装配，全仓无外部类直接引用它们，行为 100% 等价。迁移后 `ingestion` 成为纯下游任务调度/执行基础设施，零业务域反向依赖！

### D2：`external.CatalogItemWriter` 改调 `catalog.CatalogService` 公开命令
- 在 `catalog.CatalogService` 增加 `updateWorkDescriptionIfPresent(UUID workId, String description)`（委托给 `CatalogRepository` 执行条件更新），替换 `CatalogItemWriter` 中的裸 `JdbcTemplate` 直写 `works` SQL；移除 `CatalogItemWriter` 的 `JdbcTemplate` 依赖。

### D3：ArchUnit 架构规则与渐进冻结策略
- 采用 `com.tngtech.archunit:archunit-junit5:1.4.2`（或 1.4.1，实测 Java 25 字节码主版本 69 兼容后锁定）。
- 立即生效的硬规则（0 豁免）：
  1. `ingestion` 不得依赖 `catalog`、`storage`、`external`、`animation`、`library`、`retrieval`、`integration`；
  2. `external` 不得直接访问 `works` 写路径或注入 `JdbcTemplate`（除历史豁免的 `SeoController`、`MangaProgressController` 与 `external` 内部持久化类）；
  3. Controller 不得注入 `JdbcTemplate`（仅精确豁免待 Wave 1-B 拆解的 `SeoController`、`MangaProgressController`）；
  4. 任何新增跨模块 `Repository` 引用立即失败（用精确白名单锁死审计基线的历史剩余项，每清理一条即收紧，禁止回流）。

### D4：资源生命周期与 Redis CAS 锁修复
- `JobEventsStream`：改用类级共享 `ExecutorService`（`Executors.newVirtualThreadPerTaskExecutor()`）+ `@PreDestroy` `shutdownNow()`，不再在每次请求时新建执行器。
- `MangaCatalogSyncHandler`：在 `syncCopyManga` 与 `syncTencent` 局部使用 `try (HttpClient client = ...)`（Java 21+ `HttpClient` 实现 `AutoCloseable`），任务结束立即释放 SelectorManager 线程与连接池；同时在构造或复用路径中零线程泄漏。
- `JobExecutor`、`BangumiService`、`MangaDiscoveryService`：补充 `@PreDestroy` 优雅关闭自建线程池。
- `SharedCacheHelper.unlock(String key, String token)`：使用标准 Redis Lua CAS 脚本 `if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end` 执行原子校验删除，防止锁过期后误删其他实例持有的锁；在无 Redis 环境下继续安全降级。
- `SearchController` 与 `ExternalRepository`：注入共享 `ObjectMapper`；`JobDispatcher` 将 `confirm.isAck()` 替换为 `confirm.ack()`。

## Risks / Trade-offs

- [迁移 3 个类到目标包后，包级私有方法可见性可能变化] → 迁移前逐一核对三类调用的 `ingestion` 类型（如 `Job`、`JobContext`、`JobHandler`、`JobResult`、`JobCreationService`、`PythonTaskRunner`、`TaskSpec`、`JobRepository`），确保所需方法为 `public`；编译与全量 125 项测试直接验证。
- [ArchUnit 首次引入依赖需从 Maven Central 拉取] → 若本地构建环境需要外网拉依赖，验证后纳入本地缓存，CI 环境直接从 Maven Central 缓存拉取。
- [回滚成本] → 零数据库迁移、零外部 API 改动，可随时 `git revert` 无损回退。

## 实测与落地记录（2026-12-02）

- **ArchUnit 版本锁定**：实测 `com.tngtech.archunit:archunit-junit5:1.4.2` 完整支持 Java 25.0.5.0.3（class file major version 69），5 项架构门禁规则全部通过。
- **跨模块 Repository 冻结基线进一步收缩**：清理 `ScheduledSyncService`、`SearchController` 与 `IntegrationController` 中未使用的跨模块 Repository 导入，加上 3 个类按域归位后，跨模块 Repository 依赖由审计基线 26 处降至 **16 处**（且 ArchUnit 同步校验冻结清单不得残留已消除项，倒逼后续波次持续收缩）。
- **单写收口实际签名**：`CatalogService.updateWorkDescription(UUID workId, String description)` 委托 `CatalogRepository.updateWorkDescription` 完成条件更新；`CatalogItemWriter` 移除 `JdbcTemplate`。
- **额外发现并顺手修复**：`SharedCacheHelper.encode`/`decode` 每次调用新建 `JsonMapper` 同步收敛为类级共享静态 `JsonMapper`。
- **全量验证**：`server/mvnw -f server/pom.xml -B clean test` 全部 **133/133** 通过（含 `ArchitectureRulesTest` 5 项、`SharedCacheHelperTest` 3 项、`WorkerLeaseFencingIT`、`OutboxReliabilityIT`、`HybridSearchBenchmarkIT`）；`-Dmaven.compiler.showDeprecation=true` 下 `JobDispatcher` 过时警告已清零。详见证验报告 `docs/validation/enforce-module-boundaries-and-resource-hygiene.md`。
