## Context

Wave 1 建立了 7 条零例外 ArchUnit 门禁（`config` 不依赖业务模块、全仓 10 模块严格 DAG），Wave 2-A/2-B 引入了持久化主题交换机 `mangashelf.events`（RabbitMQ）与轻量韧性网关 `ProviderResilienceGuard`。Wave 2-C 直接复用这两项基础设施完成缓存跨实例一致、内存有界治理与播放快解预算收敛。

## Goals / Non-Goals

**Goals:**
- 任意节点（含 Worker 侧目录同步 / 评分重算，或任意 API 实例写操作）触发 `HotspotCache` 失效后，所有在线 API 实例在百毫秒内同步失效本机 L1 缓存；
- 消除全部已审计的缓存失效键名不匹配缺陷与无界内存 Map；
- 同剧集并发播放快解的「等锁 + HTTP 抓取 + 302 探测」严格共享单一 6 秒总预算，并接入 `ProviderResilienceGuard` 按源隔离；
- 全量测试（含真实 RabbitMQ 广播失效测试与 ArchUnit 7/7 门禁）通过。

**Non-Goals:**
- 不引入 Redis Pub/Sub 强依赖（生产默认可关闭 Redis，RabbitMQ 是系统必选基础设施，复用 `mangashelf.events` 即可覆盖所有多实例部署形态）；
- 不改变既有 `HotspotCache` 的 SingleFlight 回源合并逻辑与 256 槽默认容量；
- 不改变 `FastPlaybackResolver` 的 6 秒单轮上限与失败回落异步 Worker 行为。

## Decisions

### D1：复用 `mangashelf.events` TopicExchange + 每 API 实例独占匿名队列实现 L1 广播失效
- `config` 新增不可变消息体 `HotspotCacheInvalidationMessage(String originInstanceId, String key, String prefix, boolean clearAll, String traceId)` 与函数式发布接口 `HotspotCacheBroadcaster`。
- `RabbitHotspotCacheBroadcaster`（`@Component`，`@ConditionalOnProperty(name = "mangashelf.hotspot-cache.broadcast-enabled", havingValue = "true", matchIfMissing = true)`）向 `mangashelf.events` 发送 routingKey=`cache.invalidate` 消息；发送异常捕获降级并计入 `mangashelf.hotspot.cache.broadcast{direction="publish",result="error"}`，绝不影响业务主流程。
- `HotspotCacheInvalidationListener`（`@Profile("api")` + 同开关）声明专属 `AnonymousQueue`（自动删除、独占、非持久化），绑定 `mangashelf.events` 的 `cache.invalidate`；收到消息后若 `originInstanceId` 等于本实例 ID 则跳过（`self_skip`），否则仅执行本地 `invalidateLocal` / `invalidatePrefixLocal` / `clearLocal`，杜绝广播风暴。
- 保留 `HotspotCache(boolean enabled, int maxEntries)` 与 `HotspotCache(boolean enabled, int maxEntries, MeterRegistry registry)` 构造器以保证全部既有单测零改动编译。

### D2：显式缓存键常量收口失效调用
- 在 `external` 新增包级或公共键前缀常量（或集中在 `HotspotCacheKeys`）对齐：
  - `catalog-`（覆盖 `catalog-page:*` 与 `catalog-count:*`）
  - `calendar`（覆盖 `calendar:*` 与 `calendar_seasons`）
  - `anime-top-genres`
  - `manga-editor-picks:`
- 修正 `BangumiService`、`CatalogRankingService`、`CatalogSyncHandler` 全部误用 metric 名的失效点，以及 `MangaSectionsService.invalidate(sourceId)` 前缀 `ms:v1:sections:<sourceId>:`。

### D3：有界内存缓存驱逐策略
- 在 `MangaSectionsService`（上限 128）、`MangaBrowserResolveService`（上限 256）、`MangaDiscoveryService`（上限 64）、`MangaRuleEngine.detailCache`（上限 64）与 `MangaRuleEngine.BOOTSTRAP_CACHE`（上限 64）统一采用「写前若超上限 → 先清理已过期条目 → 仍满则驱逐最早过期条目」的轻量有界逻辑，避免粗暴全清导致缓存雪崩。

### D4：播放快解分段锁 + 共享 6 秒截止时间 + `ProviderResilienceGuard`
- `ExternalService` 使用固定大小 `ReentrantLock[128]` 分段锁替代无界 `ConcurrentHashMap<UUID, Object>`；进入快解前计算 `deadline = System.nanoTime() + FAST_TIMEOUT.toNanos()`，调用 `lock.tryLock(remainingNanos, TimeUnit.NANOSECONDS)`；若等锁耗尽预算则立即跳过同步快解回落异步队列。
- `FastPlaybackResolver.tryResolveMacCms(episodeUrl, referer, cookie, deadlineNanos, resilience, providerKey)` 复用同一 `deadline`，并将 `fetchPageHtml` 的实际 HTTP 请求包裹在 `resilience.execute(providerKey, "fast_resolve", ...)` 中：上游 5xx / IO / 超时计入断路器，断路器 `OPEN` 或 `BULKHEAD_REJECTED` 时直接回落 `Optional.empty()` 转入异步 Worker 队列，既保护 API 线程池又不改变既有回落契约。

## Risks / Trade-offs

- [部分无 RabbitMQ 容器的 `@SpringBootTest`（如 `HybridSearchBenchmarkIT`）不启用 `api` profile 且 `auto-startup=false`] → `HotspotCacheInvalidationListener` 标注 `@Profile("api")`，广播发布器在 MQ 不可达时捕获降级，确保 `HybridSearchBenchmarkIT` 启动零受阻。
- [分段锁 128 槽在极少数不同剧集 hash 碰撞时可能短暂串行] → 碰撞概率 < 0.8%，且受共享 6s 预算与 `tryLock` 保护，换取零内存泄漏和确定性预算上限。

## 实测与二审闭环记录（2026-12-03）

- **SingleFlight 与失效并发隔离**：`HotspotCache` 增加轻量 `mutationLock` 保护 `store` 与 `inflight` 的变更边界（DB `loader.get()` 保留在锁外），失效时同步剥离在途 flight，旧回源完成后校验 flight 身份，彻底杜绝「失效在途回源写回旧值」。
- **非阻塞有界广播器**：`RabbitHotspotCacheBroadcaster` 改为 256 槽有界单线程后台发送 + Broker Correlated Confirm 监听，业务线程非阻塞入队（队满记 `publish/dropped`），并补充 `@PreDestroy` 优雅关闭；`HotspotCacheInvalidationListener` 增加畸形消息拦截与合法 `traceId` MDC 透传。
- **短预算超时与 4xx/429 分类**：`ProviderResilienceGuard` 引入 `CallerBudgetExceededException`（`budget_exhausted`，不计为上游故障且释放半开资格）；`FastPlaybackResolver` 区分 `< 2s` 调用方短剩余预算与真实上游超时，同时将页面 `429`/5xx 记为上游故障、其余 4xx 记为 `client_error` 防止半开态误闭。
- **Bangumi 缓存失效补齐**：`matchCalendarToCatalog`、`enrichMetadata` 与 `enrichCatalogItemOnDemand` 按实际写入影响补齐 `CATALOG` 前缀与 `ANIME_TOP_GENRES` 失效。
- **全量验证**：`server/mvnw -f server/pom.xml -B test` **164/164 通过**（耗时 `01:27 min`），真实 RabbitMQ 跨实例广播陈旧窗口观测上界 **11.852 ms**，`ArchitectureRulesTest` 7/7 零例外通过。详见证验报告 `docs/validation/harden-cache-consistency-and-fast-resolve.md`。
