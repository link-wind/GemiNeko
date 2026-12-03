# Wave 2-C 验证报告：多级缓存跨实例一致性、有界内存缓存与播放快解总预算

> 变更：`harden-cache-consistency-and-fast-resolve`  
> 日期：2026-12-03  
> 环境：macOS / OpenJDK 25.0.5 / Spring Boot 4.1.2 / PostgreSQL 18 (`pgvector:pg18`) / RabbitMQ 4 (`rabbitmq:4-management`) / ArchUnit 1.4.2  
> 范围：零 Flyway DDL 变更、零外部 HTTP API 变更，100% 遵守 7 条零例外 ArchUnit 门禁。

---

## 1. 交付能力清单

1. **L1 `HotspotCache` 跨实例广播失效与 SingleFlight 并发隔离（`config`）**：
   - 新增 `HotspotCacheInvalidationMessage`、`HotspotCacheBroadcaster`、`RabbitHotspotCacheBroadcaster`（异步有界 256 槽单线程队列 + Broker Correlated Publisher Confirm + `@PreDestroy` 关闭，绝不阻塞业务线程）与 `@Profile("api")` 的 `HotspotCacheInvalidationListener`（独占 `AnonymousQueue` 绑定 `mangashelf.events` 路由键 `cache.invalidate`，带 `traceId` 合法校验与 MDC 透传）。
   - `HotspotCache` 以同步边界协调 SingleFlight `inflight` 与 `store` 变更（DB 回源保留在锁外）：失效立即剥离在途 flight，旧回源完成后绝不把陈旧快照写回覆盖新值；收端严格校验发送方与唯一非空失效范围，拒绝畸形广播并计入 `mangashelf.hotspot.cache.broadcast{direction="receive",result="invalid"}`。
   - 提供一键回滚开关 `mangashelf.hotspot-cache.broadcast-enabled`（环境变量 `MANGASHELF_HOTSPOT_CACHE_BROADCAST_ENABLED`，默认 `true`）。
2. **修复全部存量缓存失效键名与遗漏广播（`external` + `external.manga`）**：
   - 新增 `HotspotCacheKeys` 常量收口 `catalog-`、`calendar`、`anime-top-genres`、`manga-editor-picks:`，修正 `BangumiService`、`CatalogRankingService`、`CatalogSyncHandler` 误传 metric 名称或漏清目录/热门分类缓存的问题。
   - 修正 `MangaSectionsService.invalidate(sourceId)` 前缀匹配错误（对齐 `ms:v1:sections:<sourceId>:`）。
3. **进程内散落 `ConcurrentHashMap` 缓存有界化（`external.manga`）**：
   - 新增 `BoundedTtlCache`（拒绝非正容量、`null` 键值与非正 TTL 误驱逐，满容时优先清过期项再驱逐最早到期项），覆盖 `MangaSectionsService`（128）、`MangaBrowserResolveService`（256）、`MangaDiscoveryService`（64）、`MangaRuleEngine.detailCache`（64）与 `BOOTSTRAP_CACHE`（64）。
4. **播放快解分段锁、6 秒共享总预算与 `ProviderResilienceGuard` 隔离（`external` + `config`）**：
   - `ExternalService.fastResolveLocks` 由无界 `ConcurrentHashMap<UUID, Object>` 替换为固定 128 槽 `ReentrantLock[]`，`tryLock` 等锁耗时与 `FastPlaybackResolver` 页面抓取/302 探测共享同一 6 秒截止时间。
   - `ProviderResilienceGuard` 新增 `CallerBudgetExceededException`（指标 `outcome="budget_exhausted"`，不计为上游故障、不误熔断健康源，并释放半开探针资格）；`FastPlaybackResolver` 将 `429`/5xx 记为上游故障、其余 4xx 记为 `client_error`（避免半开态被 4xx 错误关闭），并在配额满/断路开/预算耗尽时安全回落异步 Worker 队列。

---

## 2. 独立二审与闭环记录

- 编码实现：委派 Codex（`gpt-6.2-sol`，`reasoningEffort=medium`）完成初版实现并通过 156 项测试。
- 独立二审：委派 Codex（`gpt-6.2-astra`，`reasoningEffort=high`）执行只读评审，识别出 4 项 Major（SingleFlight 与失效并发竞态、Bangumi 写入漏清目录/分类缓存、RabbitMQ 同步广播阻塞风险、本地短剩余预算误触发健康源断路）、4 项 Minor（4xx/429 状态分类、畸形广播与 `traceId` MDC、并发桩执行器与配额耗尽用例、广播延迟采样纯净度）与 1 项 Nit（`BoundedTtlCache` 非正容量与非正 TTL 边界），已全部修复并补充回归用例。

---

## 3. 自动化验证结果

```bash
JAVA_HOME="/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home" \
  server/mvnw -f server/pom.xml -B test
```

- **结果**：`Tests run: 164, Failures: 0, Errors: 0, Skipped: 0`（总耗时 `01:27 min`，退出码 `0`）。
- **核心新增/增强实测数据**：
  - `HotspotCacheBroadcastIT`（真实 RabbitMQ 4 + 两个独立 `api` Spring 上下文 + Correlated Publisher Confirm）：跨实例陈旧窗口观测上界 **11.852 ms**，`broker/ack = 1`、`receive/ok = 1`、`receive/self_skip = 1`。
  - `HotspotCacheTest`（7/7）：验证 SingleFlight 在途失效防旧值覆盖、畸形广播拦截（`receive/invalid`）、Broker 阻塞时不卡调用线程与队满丢弃（`publish/dropped`）。
  - `ExternalServiceFastResolveTest`（2/2，耗时 `6.036 s`）：4 线程并发 HTTP 桩验证 128 槽分段锁串行化 + 共享 6 秒总预算回落，以及同源 Bulkhead 配额满时 `< 500 ms` 零触达上游直接建异步任务。
  - `FastPlaybackResolverTest`（8/8，耗时 `6.217 s`）：验证短剩余总预算超时计为 `budget_exhausted` 不误熔断健康源、半开探针遇 403 保持半开、遇 429 重开断路。
  - `BangumiEnrichAndIcsTest`（7/7）：验证 `matchCalendarToCatalog` 一并失效日历、目录页/总数与热门分类缓存。
  - `MangaSectionsServiceTest`（4/4）：验证同源全尺寸前缀失效、128 槽上限、先过期后最早到期驱逐与非法参数不误驱逐有效项。
  - `ArchitectureRulesTest`（7/7 零例外）与 `HybridSearchBenchmarkIT`（6/6，无 RabbitMQ 正常启动）全部通过。

---

## 4. 回滚与已知限制

- **即时回滚**：设置 `MANGASHELF_HOTSPOT_CACHE_BROADCAST_ENABLED=false` 可立即关闭跨实例广播退回本地 L1；零数据库迁移，可随时 `git revert`。
- **边界说明**：L1 跨实例广播属于尽力低延迟失效，Broker 异常或队满丢弃时本地立即清理，对端 API 实例在既有短 TTL（30s–5m）到期后自然刷新；`MangaSectionsService.invalidate` 仅清理当前实例 L1，Redis 二级分区缓存按既有 10 分钟 TTL 到期。
