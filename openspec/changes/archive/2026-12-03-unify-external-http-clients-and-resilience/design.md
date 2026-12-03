# Design: Wave 4-A 统一 ExternalHttpClients 工厂与全外部源韧性覆盖

## 1. 设计目标与边界

- **只改运行时数据面，不搬包**：本波不移动任何业务包路径（包拆解留给 Wave 4-B），避免逻辑修改与大面积文件移动耦合。
- **不引入第三方 HTTP 客户端依赖**：继续使用 JDK 25 原生 `java.net.http.HttpClient`，仅在 `com.mangashelf.config` 内集中创建、缓存与销毁。
- **保留全部既有行为契约**：代理校验错误信息、显式直连行为（`NO_PROXY`）、重定向策略、HTTP/1.1 协议选择、429 退避、404 负缓存及所有单元测试构造兼容性保持不变。

## 2. `com.mangashelf.config.ExternalHttpClients` 设计

置于 `com.mangashelf.config`（不反向依赖任何业务模块，满足 `configMustNotDependOnOtherModules`，同时为 Wave 4-B 独立 `com.mangashelf.seo` 提前铺路）：

- **不可变缓存键 `ClientSpec`**：
  `(Duration connectTimeout, HttpClient.Redirect followRedirects, HttpClient.Version version, ProxyMode proxyMode, String proxyHost, int proxyPort)`
  - `ProxyMode`：`SYSTEM`（沿用 JVM 默认代理）、`DIRECT`（显式 `HttpClient.Builder.NO_PROXY`）、`EXPLICIT`（`ProxySelector.of(new InetSocketAddress(host, port))`）。
- **线程安全生命周期**：
  - 使用内部锁或原子关闭状态保证 `getOrCreate(ClientSpec)` 与 `@PreDestroy close()` 并发互斥：关闭后拒绝新创建，关闭时遍历全部已创建实例调用 `client.close()`，单实例关闭异常记录告警并继续关闭其余实例，确保零泄漏与幂等关闭；
  - 凡从 `ExternalHttpClients` 借用的 `HttpClient`，所有权统一归 `ExternalHttpClients`，调用方不得自行关闭（私有测试构造器传入的自定义 `HttpClient` 仍由调用方或测试自行管理）。
- **工厂方法族**：
  - `client(Duration connectTimeout, HttpClient.Redirect followRedirects)` → `ProxyMode.SYSTEM`
  - `direct(Duration connectTimeout, HttpClient.Redirect followRedirects, HttpClient.Version version)` → `ProxyMode.DIRECT`
  - `optionalHttpProxy(String proxyUrl, Duration connectTimeout, HttpClient.Redirect followRedirects)` → 空白走 `SYSTEM`，非空解析 `http://host:port` 或 `host:port`（缺端口默认 80，校验合法端口，兼容 `BangumiService.resolveProxyUri`）走 `EXPLICIT`
  - `strictHttpProxy(String proxyUrl, String invalidMessage, Duration connectTimeout, HttpClient.Redirect followRedirects, HttpClient.Version version)` → 空白走 `DIRECT`；非空严格校验 `http` 协议、非空 host、显式合法端口（1..65535）且 `userInfo == null`，否则抛 `IllegalArgumentException(invalidMessage)`（兼容 `BilibiliHttpClient`、`CopyMangaHttpDetailService`、`CopyMangaHttpReaderService`）
  - `lenientHttpProxy(String proxyUrl, Duration connectTimeout, HttpClient.Redirect followRedirects, HttpClient.Version version)` → 空白或非法时告警并降级 `DIRECT`（兼容 `MangaCatalogSyncHandler` 拷贝源）。

## 3. 17 处 `HttpClient.newBuilder()` 迁移清单

| 生产类 | 现有数量 | 迁移后获取方式 |
| --- | ---: | --- |
| `BangumiService` | 1 | `httpClients.optionalHttpProxy(cfg.proxy(), TIMEOUT, NORMAL)` |
| `CatalogRankingService` | 1 | `httpClients.optionalHttpProxy(cfg.proxy(), TIMEOUT, NORMAL)` |
| `CatalogSyncHandler` | 1 | `httpClients.client(HTTP_TIMEOUT, NEVER)` |
| `CoverCacheService` | 1 | `httpClients.client(FETCH_TIMEOUT, NORMAL)` |
| `FastPlaybackResolver` | 2 | 改为 Spring `@Component` 注入 `ExternalHttpClients`（`NO_REDIRECT` 与 `NORMAL` 两规格缓存复用），纯静态辅助方法 `directVideoKind` / `extractMacCmsPlayerUrl` / `providerKey` 保持静态；测试可显式注入 `ExternalHttpClients` |
| `RuleEngine` | 1 | `httpClients.client(HTTP_TIMEOUT, NORMAL)` |
| `SeoRenderService` | 2 | Spring 构造注入 `ExternalHttpClients`（`10s, NEVER`）；包级测试构造不再调用 `HttpClient.newBuilder()`，改收 `ExternalHttpClients` 或 `HttpClient` |
| `BilibiliHttpClient` | 1 | `httpClients.strictHttpProxy(..., "哔哩 HTTP 代理必须是带端口且不含凭据的 http 地址", 10s, NEVER, HTTP_1_1)`，`ownsClient = false` |
| `CopyMangaBrowserSource` | 1 | `httpClients.client(12s, NEVER)` |
| `CopyMangaHttpDetailService` | 1 | `httpClients.strictHttpProxy(..., "拷贝 HTTP 代理必须是带端口且不含凭据的 http 地址", 10s, NEVER, HTTP_1_1)` |
| `CopyMangaHttpReaderService` | 1 | `httpClients.strictHttpProxy(..., "拷贝 HTTP 代理必须是带端口且不含凭据的 http 地址", 10s, NEVER, HTTP_1_1)` |
| `MangaCatalogSyncHandler` | 2 | CopyManga：`lenientHttpProxy(..., 10s, NEVER, HTTP_1_1)`；Tencent：复用 `client(12s, NORMAL)`，移除每次同步 `try (HttpClient ...)` |
| `MangaRuleEngine` | 1 | `httpClients.client(HTTP_TIMEOUT, NEVER)` |
| `TencentPlainDecoder` | 1 | `httpClients.client(12s, NEVER)` |

## 4. `ProviderResilienceGuard` 扩展与在线/后台隔离策略

### 4.1 `executeHttp` 统一状态码分类
在 `ProviderResilienceGuard` 新增：
- `public <T> HttpResponse<T> executeHttp(String provider, String operation, CheckedSupplier<HttpResponse<T>> action) throws Exception`
- `public <T> HttpResponse<T> executeHttp(String provider, String operation, Duration maxAcquireWait, CheckedSupplier<HttpResponse<T>> action) throws Exception`

行为约定：
- `enabled == false` 时仅记录指标并透传执行；
- `enabled == true` 时进入三态断路器与按源信号量配额：
  - `status == 429 || status >= 500`：记为上游故障（推进 `onFailure`、记录 `rate_limited` 或 `upstream_5xx`），**同时原样返回 `HttpResponse`** 给调用方保留既有重试/退避/错误提示逻辑；
  - 其余 `4xx`（400/401/403/404 等）：不记为上游故障（`HALF_OPEN` 探针调用 `abortProbeIfNeeded` 释放探针位而不误关或误开断路器），记录 `client_error`，原样返回 `HttpResponse`；
  - `status < 400`：记为成功（`onSuccess`、`success`），原样返回 `HttpResponse`；
  - 传输异常（`IOException`/超时）与现有 `execute` 一致推进 `onFailure`；`InterruptedException` / `CallerBudgetExceededException` 不计入上游故障。
- 对于流式下载（`CoverCacheService` 使用 `BodyHandlers.ofInputStream()`），在 `ProviderResilienceGuard.execute` 作用域内覆盖整个 HTTP 响应头检查与流拷贝落盘（仅对 `429`/`5xx` 或传输异常计故障，`4xx` 负缓存不触发断路器），确保信号量真实保护完整流传输窗口。

### 4.2 在线交互与后台同步 Provider Key 隔离表

| 类别 | 类 / 入口 | Provider Key | Operation 示例 |
| --- | --- | --- | --- |
| 在线（保留兼容） | `BangumiService`（按需查询/封面代理）、`SeoRenderService`、`FastPlaybackResolver` | `bangumi` / `anilist` / `indexnow` / `playback:<host>` | 沿用既有 |
| 在线（保留兼容） | `BilibiliHttpClient`（`detail`/`hot`/`search`/`index`/`image`/在线指纹） | `bilibili` | `ComicDetail` / `HomeHot` / `ImageDownload` 等 |
| 在线（新增） | `RuleEngine` | `rule:<host>` | `search_api` / `fetch_html` |
| 在线（新增） | `CoverCacheService`、`BangumiService`（在线封面/横幅代理） | `cover:<host>` | `fetch` / `bangumi_cover` / `bangumi_banner` |
| 在线（新增） | `CopyMangaHttpDetailService` / `CopyMangaHttpReaderService` / `CopyMangaBrowserSource` | `copymanga` | `detail_api` / `reader_api` / `rank` / `version` / `search_genre` |
| 在线（新增） | `MangaRuleEngine` | `manga-rule:<host>` | `fetch` |
| 在线（新增） | `TencentPlainDecoder` | `tencent` | `decode_pages` |
| 后台同步（新增隔离） | `BilibiliHttpClient.classPage`（含独立同步指纹槽） | `sync:bilibili` | `ClassPage` / `Fingerprint` |
| 后台同步（新增隔离） | `CatalogSyncHandler`、`BangumiService.attachViaSearch` | `sync:catalog:<host>` | `fetch_page` / `reverse_search` |
| 后台同步（新增隔离） | `CatalogRankingService`、`BangumiService` 后台批处理/同步/预热 | `sync:bangumi` / `sync:anilist` / `sync:bangumi-data` / `sync:cover:<host>` | `search_subject` / `get_subject` / `search_media` / `bangumi_cover` |
| 后台同步（新增隔离） | `MangaCatalogSyncHandler` | `sync:copymanga` / `sync:tencent` | `sync_page` |

> 隔离语义：`sync:bilibili`、`sync:copymanga`、`sync:tencent`、`sync:bangumi` 的并发配额与断路器完全独立于 `bilibili`、`copymanga`、`tencent`、`bangumi`，后台同步遇到上游限流或 5xx 熔断时，用户在线阅读、检索和日历访问不受牵连。

## 5. ArchUnit 第 8 条门禁

在 `ArchitectureRulesTest` 新增 `onlyExternalHttpClientsMayCreateHttpClients`：
- 禁止 `com.mangashelf..` 下除 `com.mangashelf.config.ExternalHttpClients` 外的任何生产类直接调用 `java.net.http.HttpClient.newBuilder()` 或 `java.net.http.HttpClient.newHttpClient()`。
- 测试代码（`DO_NOT_INCLUDE_TESTS`）不受限制，方便单元测试创建本地隔离客户端。

## 6. 验证策略

1. `ExternalHttpClientsTest`：缓存复用、不同规格区分、严格代理校验（含非法协议/缺端口/带凭据拒绝）、可选代理默认端口 80、宽容代理降级直连、关闭幂等及关闭后拒绝创建；
2. `ProviderResilienceGuardTest` 扩展：`executeHttp` 对 200 / 404 / 403 / 429 / 503 的三态断路行为验证，以及 `HALF_OPEN` 下 404/403 不误闭合也不误打断探针；
3. 本地 Stub 端到端隔离测试（如 `ExternalResilienceCoverageTest`）：真实本地 `HttpServer` 桩验证 `sync:bilibili` 连续 503 熔断后在线 `bilibili` 仍低延迟成功、`CopyMangaHttpDetailService` / `RuleEngine` / `MangaRuleEngine` / `TencentPlainDecoder` / `CoverCacheService` 对 5xx 触发断路、对 404 不误断路；
4. `ArchitectureRulesTest` 8/8 全绿 + Java 25 全量 Maven 测试（含全部 PG 18 / RabbitMQ 4 容器 IT）+ `openspec validate --all --strict`。

---

## 7. 实施与独立二审修订记录（2026-12-03）

经独立只读二审（Gemini 4 Neon `xhigh`）核查并完成以下关键加固：

1. **断路器状态机并发安全与异常安全（C3 / M2）**：
   - `ProviderResilienceGuard.ProviderState` 引入单调递增周期号 `epoch`，`tryEnterCircuit` 返回 `Entry(epoch, halfOpenProbe)`，`onSuccess`/`onFailure`/`abortProbeIfNeeded` 仅处理匹配当前 `epoch` 的调用，杜绝 `CLOSED` 迟到响应抹除新打开的 `OPEN` 状态或破坏 `HALF_OPEN` 探针；
   - 合并 `execute` 与 `executeHttp` 公共执行骨架，通过 `settled` 标志在 `finally` 中兜底释放探针位，避免 `Error` 永久锁死 `HALF_OPEN`。
2. **`BilibiliHttpClient` 精准状态码与双指纹隔离（C1 / M3）**：
   - 取消外层 `executeUnchecked` 包裹，全部 RPC、匿名指纹与页图请求统一下沉至 `exchangeGuarded` → `resilience.executeHttp(...)`；HTTP 4xx、业务 `code != 0` 与 `InterruptedException` 不再误触发断路；
   - 拆分为 `liveFingerprint` 与 `syncFingerprint` 两把独立锁与缓存槽，消除后台同步刷指纹对在线阅读的跨角色锁阻塞。
3. **批处理熔断保护与上层 503 透传（C2 / M1 / M3 / M5 / m3 / m4）**：
   - `CatalogRankingService` 不再吞掉 `ProviderUnavailableException`，双源熔断时即刻中止循环且绝不为未核查条目写入 `enriched_at = now()`；
   - `MangaCatalogSyncHandler` 在 `sync:tencent` / `sync:copymanga` / `sync:bilibili` 熔断时即刻中止且不回落至在线规则源，若 0 条入库则显式抛出 `TransientJobException("UPSTREAM_CIRCUIT_OPEN")`；
   - `BangumiService` 后台同步/批处理/封面预热全面切至 `sync:*` key，按需回填遇到熔断不写 24h 负缓存；
   - `CoverCacheService` 按图床主机拆分为 `cover:<host>`，熔断短路不写 60s 负缓存；
   - `ExternalService.parseEpisodes` 与 `MangaSourceController`（`rank`/`sections`/`search`）补齐 `ApiException` 透传，正确返回 HTTP `503`；
   - 全部短重试与 429 退避在 `Thread.sleep` 前检查断路器状态，已 `OPEN` 时立即短路退出。
4. **代理安全脱敏与 ArchUnit 增强（M4 / m1 / m2 / m5）**：
   - `ExternalHttpClients` 改用 `InetSocketAddress.createUnresolved` 避免锁内阻塞 DNS 与钉死旧 IP；Docker 回环改写结构化支持 `127.0.0.1`/`localhost`/`[::1]`；所有代理异常不再挂载原始 `URI.create` cause，`sanitizeProxyForLog` 截断 path/query/fragment，杜绝凭据泄露；
   - `ArchitectureRulesTest` 第 8 条规则补齐方法引用 `HttpClient::newBuilder` / `HttpClient::newHttpClient` 拦截。
5. **实测结果**：Java 25 全量后端测试 **213/213 通过（0 失败、0 错误、0 跳过，耗时 1 分 32 秒）**，含 **ArchUnit 8/8** 与全部真实 PostgreSQL 18 + RabbitMQ 4 容器集成测试。
