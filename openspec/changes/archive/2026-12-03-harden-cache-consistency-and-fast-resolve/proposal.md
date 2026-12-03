## Why

Wave 2-A / 2-B 完成了通用领域事件 Outbox、搜索文档增量同步与外部源韧性保护，但对照 `docs/BACKEND_AUDIT.md` §5、§6、§8，缓存一致性与播放快解仍存在 4 类真实运行隐患：
1. **L1 `HotspotCache` 缺乏跨实例广播失效**：多 API 实例或 Worker 执行目录同步（`CatalogSyncHandler`）、评分重算（`CatalogRankingService`）与 Bangumi 刷新后，仅清理当前进程本地 `HotspotCache`，导致其他 API 实例在 TTL 内持续读到陈旧数据；
2. **存量缓存失效键名不匹配**：`BangumiService`、`CatalogRankingService`、`CatalogSyncHandler` 多处误传指标名（`catalog_page`、`catalog_count`、`catalog_genres`、`manga_editor_picks`）或漏用前缀失效（`calendar`），`MangaSectionsService.invalidate(sourceId)` 误匹配 `sourceId + ":"` 而非实际前缀 `ms:v1:sections:<sourceId>:`，导致主动失效实际未命中；
3. **散落进程内 `ConcurrentHashMap` 缺少容量上限**：`MangaSectionsService`、`MangaBrowserResolveService`、`MangaDiscoveryService`、`MangaRuleEngine.BOOTSTRAP_CACHE` 及 `ExternalService.fastResolveLocks` 无上限增长，长跑存在内存泄漏风险；
4. **同步播放快解串行锁未计入 6 秒总预算且未接入韧性网关**：`ExternalService.resolvePlayback` 使用无界 `fastResolveLocks` + `synchronized` 阻塞等待，同剧集并发请求在排队后仍重新计算 6s 网络预算，实际总耗时可超过 6s，且快解 HTTP 请求未纳入 `ProviderResilienceGuard` 按源隔离保护。

本变更作为 **Wave 2-C**，在零 Flyway DDL 与零外部 HTTP 契约破坏的前提下，彻底收敛多级缓存跨实例一致性、进程内有界缓存与播放快解总预算。

## What Changes

1. **L1 `HotspotCache` 跨实例广播失效与键名修复（`config` + `external`）**：
   - 在 `config` 新增 `HotspotCacheInvalidationMessage`、`HotspotCacheBroadcaster` 接口、基于 RabbitMQ `mangashelf.events`（路由键 `cache.invalidate`）的发布器与 `@Profile("api")` 独占匿名广播队列消费者；由开关 `mangashelf.hotspot-cache.broadcast-enabled`（默认 `true`）控制，支持一键回滚；
   - `HotspotCache` 在 `invalidate` / `invalidatePrefix` / `clear` 时先清本地再异步/容错广播（附带 `originInstanceId` 跳过本机回环，MQ 不可用时降级告警并计入 Micrometer 指标 `mangashelf.hotspot.cache.broadcast`）；
   - 统一修复 `BangumiService`、`CatalogRankingService`、`CatalogSyncHandler` 的失效键/前缀（`catalog-`、`calendar`、`anime-top-genres`、`manga-editor-picks:`）以及 `MangaSectionsService.invalidate(sourceId)` 前缀匹配错误。
2. **有界化进程内 `ConcurrentHashMap` 缓存（`external` + `external.manga`）**：
   - 为 `MangaSectionsService.cache`、`MangaBrowserResolveService.cache`、`MangaDiscoveryService.cache`、`MangaRuleEngine.BOOTSTRAP_CACHE` 与 `MangaRuleEngine.detailCache` 补齐显式容量上限与「先清过期、仍满驱逐最早到期项」逻辑；
   - `ExternalService.fastResolveLocks` 由无界 `ConcurrentHashMap<UUID, Object>` 替换为固定 128 槽分段 `ReentrantLock[]`，内存严格 O(1) 有界。
3. **播放快解共享 6 秒总预算与韧性网关保护（`external`）**：
   - `ExternalService.resolvePlayback` 在进入快解前统一计算 6 秒 `deadline`，同剧集分段锁使用 `tryLock(remainingNanos, TimeUnit.NANOSECONDS)`，锁等待耗时计入同一总预算；锁获取超时或剩余预算耗尽直接回落异步队列，不再叠加算时；
   - `FastPlaybackResolver` 增加接受共享 `deadline` 与可选 `ProviderResilienceGuard` 的重载，将上游播放页拉取与 302 探测纳入按源隔离（`playback:<host>`）与 Micrometer 指标采集；断路或配额满时安全回落异步队列不阻塞 API 线程。
4. **测试与真实容器验证**：
   - 新增单测覆盖有界缓存驱逐、`MangaSectionsService.invalidate`、同剧集锁等待共享总预算、`FastPlaybackResolver` 断路/快解隔离；
   - 新增真实 RabbitMQ 集成测试验证两台模拟 API 实例（两个独立 `HotspotCache` 绑定匿名广播队列）在 Worker/对端实例触发失效后毫秒级同步失效并测得陈旧窗口。

## Capabilities

无数据库迁移与外部 HTTP 契约破坏（`skip_specs: true`）；所有现有端点、响应字段与缓存 TTL 语义保持兼容。

## Impact

- 零 Flyway 迁移，100% 遵守 7 条零例外 ArchUnit 门禁（`config` 不依赖业务模块，全仓严格 10 模块 DAG）。
- 回滚：通过 `mangashelf.hotspot-cache.broadcast-enabled=false` 可立即关闭跨实例广播退回本地 L1，整体改动可随时 `git revert`。
