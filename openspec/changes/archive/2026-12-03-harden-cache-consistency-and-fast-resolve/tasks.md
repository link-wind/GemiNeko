## 1. L1 缓存跨实例广播失效与失效键修复

- [x] 1.1 在 `config` 新增 `HotspotCacheInvalidationMessage`、`HotspotCacheBroadcaster`、`RabbitHotspotCacheBroadcaster` 与 `@Profile("api")` 的 `HotspotCacheInvalidationListener`（独占匿名队列绑定 `mangashelf.events` `cache.invalidate`），扩展 `HotspotCache` 本地失效、SingleFlight 隔离与异步有界广播及 Micrometer 指标，并在 `application.yml` 增加 `mangashelf.hotspot-cache.broadcast-enabled` 开关
- [x] 1.2 统一修复 `BangumiService`、`CatalogRankingService`、`CatalogSyncHandler` 的 `HotspotCache` 失效键/前缀，以及 `MangaSectionsService.invalidate(sourceId)` 前缀匹配错误

## 2. 有界进程内缓存治理

- [x] 2.1 为 `MangaSectionsService.cache`、`MangaBrowserResolveService.cache`、`MangaDiscoveryService.cache`、`MangaRuleEngine.detailCache` 与 `MangaRuleEngine.BOOTSTRAP_CACHE` 增加显式容量上限与「先清过期再驱逐最早到期项」逻辑（`BoundedTtlCache`）

## 3. 播放快解总预算与韧性网关接入

- [x] 3.1 将 `ExternalService.fastResolveLocks` 改为 128 槽分段 `ReentrantLock[]`，把等锁耗时纳入与 `FastPlaybackResolver` 共享的 6 秒总预算，并为 `FastPlaybackResolver` 接入可选 `ProviderResilienceGuard` 按源隔离保护（含短预算防误熔断与 4xx/429 精准分类）

## 4. 自动化测试、容器验证与归档

- [x] 4.1 补充单测与真实 RabbitMQ 跨实例广播失效集成测试（覆盖广播失效与回环跳过、SingleFlight 竞态、畸形消息与阻塞队列、有界缓存驱逐、`MangaSectionsService.invalidate`、同剧集锁共享预算、配额饱和回落与短预算/半开 403/429 分类）
- [x] 4.2 跑通全量后端测试（164/164，含 ArchUnit 7/7 与全部容器集成测试）及独立二审评审（`gpt-6.2-astra` / `high`），撰写 `docs/validation/harden-cache-consistency-and-fast-resolve.md` 并归档变更
