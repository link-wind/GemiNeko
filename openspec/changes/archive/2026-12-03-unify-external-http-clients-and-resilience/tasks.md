## 1. 统一 HTTP 客户端工厂与韧性网关扩展

- [x] 1.1 在 `com.mangashelf.config` 新增 `ExternalHttpClients`（不可变 `ClientSpec` 缓存、线程安全 `@PreDestroy` 关闭、`client`/`direct`/`optionalHttpProxy`/`strictHttpProxy`/`lenientHttpProxy` 方法、非阻塞 `createUnresolved` 代理与脱敏异常/日志）
- [x] 1.2 在 `ProviderResilienceGuard` 新增 `executeHttp` 重载与状态周期号 `epoch` 防竞态机制（精确区分 2xx-3xx / 非 429 的 4xx / 429 与 5xx / 传输异常，保留原始 `HttpResponse` 返回，且 `Error` 下可靠释放 `HALF_OPEN` 探针位）

## 2. 全仓 17 处 `HttpClient.newBuilder()` 迁移

- [x] 2.1 迁移番剧与 SEO 相关类：`BangumiService`、`CatalogRankingService`、`CatalogSyncHandler`、`CoverCacheService`、`FastPlaybackResolver`（收敛为 `@Component` 并注入 `ExternalService`）、`RuleEngine`、`SeoRenderService`
- [x] 2.2 迁移外部漫画相关类：`BilibiliHttpClient`、`CopyMangaBrowserSource`、`CopyMangaHttpDetailService`、`CopyMangaHttpReaderService`、`MangaCatalogSyncHandler`（含消除 `syncCopyManga` / `syncTencent` 每次同步新建客户端）、`MangaRuleEngine`、`TencentPlainDecoder`
- [x] 2.3 确保除 `ExternalHttpClients` 外生产代码零残留 `HttpClient.newBuilder()` / `HttpClient.newHttpClient()`，且所有外部类不再误关闭共享 `HttpClient`

## 3. 全量外部源接入 `ProviderResilienceGuard`（在线/后台隔离）

- [x] 3.1 为在线交互入口接入韧性保护：`BilibiliHttpClient`（改走 `executeHttp` + 独立在线指纹槽）、`RuleEngine`（`rule:<host>`）、`CoverCacheService` 与 `BangumiService` 封面/横幅代理（`cover:<host>`，熔断不写 60s 负缓存）、`CopyMangaHttpDetailService`/`CopyMangaHttpReaderService`/`CopyMangaBrowserSource`（`copymanga`）、`MangaRuleEngine`（`manga-rule:<host>`）、`TencentPlainDecoder`（`tencent`），并修正 `ExternalService.parseEpisodes` 与 `MangaSourceController` 透传 `503`
- [x] 3.2 为后台批量同步入口接入独立隔离 key：`BilibiliHttpClient.classPage`（`sync:bilibili` + 独立同步指纹槽）、`CatalogSyncHandler` 与 `BangumiService.attachViaSearch`（`sync:catalog:<host>`）、`CatalogRankingService` 与 `BangumiService` 后台批处理/预热（`sync:bangumi` / `sync:anilist` / `sync:bangumi-data` / `sync:cover:<host>`，熔断即刻中止且不误写 `enriched_at`）、`MangaCatalogSyncHandler`（`sync:copymanga` / `sync:tencent`，熔断不泄漏到在线规则源并按需抛出 `UPSTREAM_CIRCUIT_OPEN`）

## 4. ArchUnit 门禁、测试与验证归档

- [x] 4.1 在 `ArchitectureRulesTest` 新增第 8 条硬门禁：除 `ExternalHttpClients` 外禁止调用或方法引用 `HttpClient.newBuilder` / `HttpClient.newHttpClient`
- [x] 4.2 新增/补充测试：`ExternalHttpClientsTest`、`ProviderResilienceGuardTest`、`ExternalResilienceCoverageTest`、`MangaResilienceCoverageTest`
- [x] 4.3 完成独立只读二审并修复全部 Critical/Major/Minor/Nit，跑通 Java 25 全量 Maven 测试（213/213）与 `openspec validate --all --strict`，产出 `docs/validation/unify-external-http-clients-and-resilience.md` 并归档提交
