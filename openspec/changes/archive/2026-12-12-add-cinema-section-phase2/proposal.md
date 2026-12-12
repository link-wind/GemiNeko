## Why

影视专区 Phase 1 已打通「三通道互补发现 + MoonTV 片源管理 + 多源聚合播放」核心闭环，但仍存在三项影响日常观影与运维效率的缺口：
1. 多数 MacCMS V10 HLS（`.m3u8`）片源在正片中插播切片广告（典型表现为 `#EXT-X-DISCONTINUITY` 异源/短时广告段或 `#EXT-X-CUE-OUT` 标记），直连播放体验受干扰；
2. 影视播放进度目前仅存于浏览器本地 `localStorage`，且尚未接入服务端统一收藏与 `/me` 个人空间，换设备无法续播、无法收藏或标记「已看完」；
3. 管理员维护片源目前仅支持手动粘贴 JSON 文本，缺少对 MoonTV 常见远端订阅链接与 Base58 编码配置的一键预览与导入能力。

Phase 2 将在不破坏既有模块严格 DAG、不中转任何视频媒体字节（DESIGN 第 11/16/19 节）的前提下，补齐这三项能力。

## What Changes

- **`.m3u8` 广告切片清洗代理（仅清洗清单文本，零视频分片中转）**：
  - 新增公开只读清单代理端点 `GET /api/v1/cinema/hls/playlist`（绑定数据库已启用片源的 `(sourceKey, vodId, line, ep)`，默认过滤成人源，严禁接收客户端任意 URL）与多码率子清单端点 `GET /api/v1/cinema/hls/variant`（仅接受服务端签发的短时效、有深度上限 HMAC-SHA256 Token）。
  - 服务端仅拉取并清洗 `.m3u8` 文本（上限 2 MiB、逐跳防 SSRF 校验、`ProviderResilienceGuard("cinema:hls:" + sourceKey)` 独立熔断），将所有 `.ts`/`.m4s` 媒体分片与 `#EXT-X-KEY` / `#EXT-X-MAP` 重写为绝对上游地址由浏览器直连 CDN；内置保守、可关闭（`adFilter=true|false`）的广告段过滤与防误删熔断护栏（超过总时长 40% 或清零分片时自动回退完整原清单），并通过响应头返回过滤段数与时长。
- **服务端影视收藏与个人空间（`/me`）历史/续播整合**：
  - 新增数据库迁移 `V44__cinema_favorites_and_progress.sql`：扩展 `favorites` 表支持第 4 类目标 `cinema`（`cinema_source_key`、`cinema_vod_id`、`cinema_title`、`cinema_cover_url`，四选一数据库级 `CHECK` 约束与部分唯一索引），并新建 `cinema_watch_progress` 表（含 `version` 乐观锁与 `CHECK` 约束，不挂 `cinema_sources` 外键以免清理片源误删个人历史）。
  - 扩展 `FavoritesController` / `FavoritesService` / `FavoriteRepository`（`/api/v1/me/favorites/cinema`、`status` 切换及 `?type=cinema` 筛选）与 `PersonalHistoryRepository`（`/api/v1/me/history`、`/api/v1/me/continue` 聚合 `cinema-watch`）；在 `com.mangashelf.external.cinema` 新增 `CinemaProgressController` / `Service` / `Repository`（`/api/v1/me/cinema-progress`，严格遵循 `expectedVersion` 与 `409 PROGRESS_CONFLICT` 语义），保持 `library` 与 `external` 零 Java 耦合。
- **可选远端订阅与 Base58 一键预览/导入（仅管理员会话）**：
  - 在 `CinemaSourceController` / `CinemaSourceService` 新增 `POST /api/v1/admin/cinema/sources/import-subscription`，支持输入远端 HTTPS/HTTP 订阅 URL 或直接粘贴 Base58 编码配置，内置纯 Java Base58 解码器、全链路防 SSRF 拉取（`Redirect.NEVER` 最多 2 跳、2 MiB 上限、10s 超时、`ProviderResilienceGuard("cinema:subscription")` 熔断）以及 `dryRun=true` 预检模式，复接既有 MoonTV 导入管线并保持事务外 DNS 校验与提交后缓存失效。
- **Web 端全链路整合**：
  - `/cinema/play`：接入 `.m3u8` 去广告代理开关与过滤统计提示（失败一键/自动回退直连）、新增影视收藏与「标记已看完」操作、登录态自动双向同步服务端进度（冲突采纳服务端快照），访客保持零 `/api/v1/me/**` 请求与本地续播。
  - `/me`：个人空间扩展为「番剧空间 / 影视空间 / 漫画空间」三频道切换（`?space=cinema`），完整承载影视继续观看、影视收藏（在看/已看完/取消收藏）与按日分组的影视观看历史。
  - `/settings`：站点管理中心影视片源面板新增「远端订阅 / Base58 导入」模式，支持先预览解析再确认导入。

## Capabilities

### New Capabilities

（无全新顶层能力目录；全部扩展归入既有 `cinema`、`library-progress` 与 `web-ui` 规范。）

### Modified Capabilities

- `cinema`: 新增受控 `.m3u8` 广告切片清洗清单代理（含 HMAC 签名子清单与零视频分片中转边界）、服务端影视观看进度持久化（统一版本冲突语义）以及管理员远端订阅 / Base58 预检与导入能力。
- `library-progress`: 扩展统一收藏 `favorites` 支持第 4 类目标 `cinema`（含 `WATCHING`/`COMPLETED` 状态），扩展个人历史与继续观看（`/api/v1/me/history`、`/api/v1/me/continue`）纳入影视观看记录，维持收藏与历史严格分离。
- `web-ui`: 扩展 `/me` 个人空间支持「影视空间」频道，升级 `/cinema/play` 支持去广告清单代理开关、收藏状态与登录态服务端进度同步，并在 `/settings` 管理员面板提供远端订阅 / Base58 导入与预览界面。

## Impact

- **数据库**：新增 `server/src/main/resources/db/migration/V44__cinema_favorites_and_progress.sql`（扩展 `favorites` 四选一约束与部分唯一索引；新增 `cinema_watch_progress` 表与索引）。
- **后端模块**：
  - `com.mangashelf.external.cinema`：新增 `CinemaHlsProxyService`、`HlsPlaylistCleaner`、`HlsTokenSigner`、`Base58Codec`、`CinemaProgressController`、`CinemaProgressService`、`CinemaProgressRepository`；扩展 `CinemaController`、`CinemaSourceController`、`CinemaSourceService`；
  - `com.mangashelf.library`：扩展 `FavoriteRepository`、`FavoritesService`、`FavoritesController`、`PersonalHistoryRepository`（零跨模块 Java 引用，保持 ArchUnit 10/10 零例外）；
  - `MangaShelfProperties`、`application.yml`、`.env.example`：新增可选 `mangashelf.cinema.hls-token-secret`（多实例场景下用于统一子清单签名密钥；未配置时自动生成进程内随机 256-bit 密钥，严禁输出日志）；
  - `SecurityConfig`：确保未登录访客对 `/api/v1/me/cinema-progress/**` 等写操作显式返回 `401 UNAUTHENTICATED`，管理端远端订阅端点维持交互式管理员会话限制（拦截 Bearer API Token）；
  - 路由契约测试：`CinemaControllerRoutesContractTest` 锁定新增端点，既有 37 条外部番剧/榜单路由不受影响。
- **前端代码**：`web/src/api.ts`、`web/src/pages/CinemaPlay.tsx`、`web/src/pages/Me.tsx`、`web/src/components/CinemaSourceAdmin.tsx` 及配套样式。
- **第三方依赖**：零新增 Maven / npm 依赖（Base58、HMAC-SHA256 与 M3U8 解析器均纯 Java 实现）。
