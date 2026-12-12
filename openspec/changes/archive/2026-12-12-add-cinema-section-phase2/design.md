## Context

参见 [proposal.md](proposal.md) 了解业务动机与范围，主设计依据为 [docs/DESIGN.md](../../../docs/DESIGN.md)（特别是第 3 节公开/私有边界、第 11 节媒体不经 API 中转、第 16 节会话与 CSRF、第 19 节日志与凭据安全）及 [ADR-001](../../../docs/adr/ADR-001-modular-monolith-and-ownership.md)。

当前系统现状与强约束：
- `com.mangashelf.external.cinema` 为 `external` 下第 5 个平级子包，仅单向依赖 `external.provider`；`com.mangashelf.library` 与 `com.mangashelf.external` 保持零 Java 依赖（通过 ArchUnit 10 条零例外门禁验证）。
- `favorites` 表（V24 + V30）当前以三选一 `CHECK` 约束与部分唯一索引承载 `work`、`manga`、`catalog` 三类目标及 `WATCHING`/`COMPLETED` 状态；`PersonalHistoryRepository` 从现有进度表聚合 `/api/v1/me/history` 与 `/api/v1/me/continue`。
- 全站所有外部 HTTP 客户端必须经由 `ExternalHttpClients` 创建，禁止业务类私自构造 `HttpClient`，且所有对外请求需接入 `ProviderResilienceGuard` 与 `CinemaUriValidator` 防 SSRF 校验。

## Goals / Non-Goals

**Goals:**
- 在**零视频分片字节中转**与**零开放代理风险**前提下，提供稳定、保守、可关闭的 `.m3u8` 广告切片清洗代理。
- 将影视收藏与观看进度纳入全站统一的数据库约束、乐观锁版本冲突保护（`409 PROGRESS_CONFLICT`）与 `/me` 个人空间（`番剧 / 影视 / 漫画` 三频道），同时维持 `library` 与 `external` 零 Java 耦合。
- 为管理员提供安全可控的远端订阅 URL / Base58 配置预检与导入能力，零新增第三方依赖。

**Non-Goals:**
- 不代理或缓存 `.ts` / `.m4s` / `.mp4` / AES 密钥二进制流（一律绝对化 URL 由浏览器直连上游 CDN）。
- 不引入定时自动拉取远端订阅的后台调度任务（仅由管理员显式触发预检/导入，避免未知外部列表无人值守变更）。
- 不为影视收藏接入番剧追更通知 Outbox 扇出（MacCMS 多源无统一全库后台同步，避免虚假或错位提醒）。
- 不引入任何外部 Maven / npm 依赖。

## Decisions

### 1. `.m3u8` 清单代理安全边界：受控目标绑定 + HMAC-SHA256 有界子清单 Token

- **主清单端点** `GET /api/v1/cinema/hls/playlist?sourceKey=&vodId=&line=&ep=&adFilter=true&includeAdult=false`：
  - 严格校验 `sourceKey` 必须为数据库中已启用片源（`includeAdult=false` 时拒绝成人源），通过 `CinemaAggregationService.detail(...)`（命中缓存）取得服务端解析出的第 `line` 线路第 `ep` 集直链；非 `hls` 类型返回 `400`，越界或不存在返回 `404`。
  - **为什么不接受 `?url=` 查询参数**：开放 URL 代理即使加 SSRF 校验也会沦为任意第三方网站的公开流量跳板与盗链放大器；绑定 `(sourceKey, vodId, line, ep)` 确保服务端只拉取管理员显式接入片源所返回的真实剧集清单。
- **多码率 Master Playlist 子清单端点** `GET /api/v1/cinema/hls/variant?token=<payloadB64Url>.<sigB64Url>`：
  - 当主清单包含 `#EXT-X-STREAM-INF` 时，服务端将每条子清单相对/绝对 URI 解析并校验公网地址后，签发短时效（2 小时）、限嵌套深度（`depth <= 2`）的紧凑 JSON 载荷 `{s: sourceKey, u: resolvedUrl, a: adFilter, d: nextDepth, e: expEpochSec}`，使用 `HmacSHA256` 签名。
  - 签名密钥来源：优先读取可选配置 `mangashelf.cinema.hls-token-secret`（环境变量 `MANGASHELF_CINEMA_HLS_SECRET`，用于多实例共享）；未配置时进程启动由 `SecureRandom` 生成 32 字节随机密钥，绝不写入日志或错误详情。
  - 常量时间 `MessageDigest.isEqual` 验签；验签失败、深度越界或已过期一律返回 `403`，零上游网络调用。
- **HTTP 拉取与韧性隔离**：
  - 使用 `ExternalHttpClients`（`Redirect.NEVER`），手写最多 2 跳重定向且每跳均经 `CinemaUriValidator.parseAndValidate` 校验；单次总超时预算 `sourceTimeoutMs`（默认 4s，上限 6s），经 `BoundedBodyHandler` 限制正文 `<= 2 MiB`，接入独立断路桶 `ProviderResilienceGuard("cinema:hls:" + sourceKey)`，避免某一 CDN 故障拖垮搜索或详情。
  - 若上游返回响应并非合法 M3U8 文本（如 HTML 错误页，首行非 `#EXTM3U`），显式返回 `502 UPSTREAM_INVALID_PLAYLIST`，供前端回退直连或提示切源。

### 2. 保守 `.m3u8` 广告清洗算法与防误删护栏（`HlsPlaylistCleaner`）

- **结构化解析**：按行解析清单，将媒体清单拆分为头部全局标签（`#EXTM3U`、`#EXT-X-VERSION`、`#EXT-X-TARGETDURATION`、`#EXT-X-MEDIA-SEQUENCE`、`#EXT-X-PLAYLIST-TYPE` 等）与由 `#EXT-X-DISCONTINUITY` 分隔的若干段块（Block）；每条媒体分片携带其关联的 `#EXTINF`、有效 `#EXT-X-KEY`、有效 `#EXT-X-MAP`、`#EXT-X-BYTERANGE`、解析后的绝对 URL 及其所在 `host + dirPrefix`。
- **绝对 URL 重写（无论 `adFilter` 开/关均执行）**：
  - 所有保留分片 URI、以及 `#EXT-X-KEY`、`#EXT-X-MAP`、`#EXT-X-MEDIA` 中的 `URI="..."` 属性一律基于**最终重定向后清单 URL** 解析为绝对 `http/https` URL；浏览器直连 CDN 获取分片与密钥，Java API 不中转媒体字节。
  - 若分片上下文在跳过某广告块后 `#EXT-X-KEY` / `#EXT-X-MAP` 发生变化，在下一保留分片前补齐当前有效 `#EXT-X-KEY` / `#EXT-X-MAP` 标签，防止 AES-128 解密上下文丢失导致花屏或卡死。
- **三条保守剔除规则（仅 `adFilter=true` 生效）**：
  1. **显式 SCTE-35 广告区间**：位于 `#EXT-X-CUE-OUT` 至 `#EXT-X-CUE-IN` 之间的分片直接剔除。
  2. **明显广告路径特征**：位于非主块且分片 URL 路径含明确广告目录/命名模式（`/ad/`、`/ads/`、`advert`、`guanggao`、`_ad_`、`-ad-`）的整块剔除。
  3. **异源/异目录短时插播块（MacCMS 最常见模式）**：当清单存在 ≥ 2 个不连续段块、且存在占总时长 > 50% 的主内容 `host + dirPrefix` 签名时，若某非主段块同时满足「`host + dirPrefix` 与主内容不同」且「段块总时长 ≤ 90 秒」，判定为插播广告段予以剔除（同时清理因段块移除而多余的相邻 `#EXT-X-DISCONTINUITY`）。
- **防误删护栏**：若拟剔除时长超过总时长 `40%` 或剔除后剩余分片为 `0`，立即中止过滤并输出未剔除的完整绝对化清单（`removedSegments = 0`），宁可保留疑似段也不破坏正片播放。
- **可观测响应头**：`Content-Type: application/vnd.apple.mpegurl; charset=utf-8`、`Cache-Control: private, max-age=60`、`X-Cinema-Ad-Removed`、`X-Cinema-Ad-Duration-Sec`。

### 3. 服务端影视收藏与观看进度数据模型（`V44`）及零耦合模块落位

- **数据库迁移 `V44__cinema_favorites_and_progress.sql`**：
  - `favorites` 表新增 4 列：`cinema_source_key text`、`cinema_vod_id text`、`cinema_title text`、`cinema_cover_url text`；通过 `DO $$` 动态查找并替换 V24 的匿名三选一 `CHECK` 为命名四选一约束 `favorites_single_target_chk`，新增附属列非空约束与部分唯一索引 `favorites_cinema_key (user_id, cinema_source_key, cinema_vod_id) WHERE cinema_vod_id IS NOT NULL`。
  - 新建 `cinema_watch_progress` 表：主键 `(user_id, source_key, vod_id)`，列含 `title`（非空）、`cover_url`、`line_index (>=0)`、`line_name`、`ordinal (>=1)`、`episode_label`、`position_ms (>=0)`、`duration_ms (>=0)`、`version (>=1)`、`updated_at`；索引 `idx_cinema_watch_progress_recent (user_id, updated_at DESC)`。
  - **为何不对 `cinema_sources` 建外键**：与 `external_manga_progress` / `favorites.manga_source` 一致，管理员随时可能删改或替换失效 MacCMS 片源，个人收藏与历史必须独立留存，用户仍可从 `/me` 跳转并通过标题聚合搜索自动切换至新片源续播。
- **模块落位与 ArchUnit 边界**：
  - `com.mangashelf.library`：`FavoriteRepository` / `FavoritesService` / `FavoritesController` 新增 `cinema` 收藏增删与 `status` 切换、`?type=cinema` 筛选；`PersonalHistoryRepository` 在 `history()` 与 `continueWatching()` 中增量查询 `cinema_watch_progress` 输出 `type = "cinema-watch"`。两类返回 DTO（`FavoriteRow` 与 `ActivityRow`）仅在末尾追加可空字段，100% 向前兼容既有前端与测试。
  - `com.mangashelf.external.cinema`：新增 `CinemaProgressRepository` / `CinemaProgressService` / `CinemaProgressController`（`/api/v1/me/cinema-progress`、`GET/PUT` 及 `/item` 单条查询/删除），完整复刻 `MangaProgressController` 的 `expectedVersion` 乐观锁与 `409 PROGRESS_CONFLICT`（`details.current`）语义。
  - **URL 安全清洗**：影视收藏与进度写入时对 `coverUrl` 做严格校验，仅允许空值、站内 `/api/v1/cinema/...` 相对路径或合法 `http://`/`https://` 地址（长度 ≤ 1000、无控制字符），拒绝 `javascript:`、`data:` 等协议。
  - **安全边界（`SecurityConfig`）**：`/api/v1/me/cinema-progress/**` 与 `/api/v1/me/favorites/**` 维持登录必选，且把未登录访客写 `/api/v1/me/cinema-progress/**` 或 `/api/v1/me/favorites/**` 时的 CSRF 拒绝显式映射为 `401 UNAUTHENTICATED`（与 `/api/v1/me/notifications/**` 一致）。

### 4. 远端订阅与 Base58 导入（`Base58Codec` + `CinemaSourceService`）

- 新增纯 Java `Base58Codec`（标准 Bitcoin 字母表 `123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz`，零第三方库），输入长度与输出字节上限均受 `2 MiB` 硬限制，非法字符显式返回 `400 INVALID_BASE58`。
- `POST /api/v1/admin/cinema/sources/import-subscription` 请求体：`{ url?, rawText?, mode: "merge"|"replace", dryRun?: boolean }`（`url` 与 `rawText` 二选一，均空或同时非法报 `400`）。
  - 若提供 `url`：在事务外经 `CinemaUriValidator.parseAndValidate` 校验公网地址 → 使用 `ExternalHttpClients`（`Redirect.NEVER`，最多 2 跳逐跳 SSRF 校验）+ `BoundedBodyHandler(2 MiB)` + 10s 超时 + `ProviderResilienceGuard("cinema:subscription")` 拉取文本；错误日志脱敏不记录 query string 或 token。
  - 解码顺序：去除首尾空白 → 若以 `{` 开头按 JSON 解析；否则先按 Base58 解码为 UTF-8 字符串再按 JSON 解析 → 校验存在 `api_site` 对象。
  - **预检模式（`dryRun=true`）**：执行与真实导入完全一致的逐条 URL/DNS 校验、与数据库当前片源对比统计预计 `imported` / `updated` / `skipped` / `deleted` / `rejected` 及预览站点摘要列表，但**不开启写事务、不改库、不清缓存**；`dryRun=false` 直接复用 `importMoonTv` 事务提交流程与提交后缓存失效。

### 5. 前端交互与状态收敛

- **`/cinema/play`（`CinemaPlay.tsx`）**：
  - 对 `kind === 'hls'` 的剧集，默认提供「去广告代理」开关（`localStorage['ms-cinema-adfilter']`，默认开启），开启时将 `<Player src>` 指向 `/api/v1/cinema/hls/playlist?sourceKey=...&vodId=...&line=...&ep=...&adFilter=true`；播放出错（`onFatal`）且当前处于代理模式时，自动降级一次至直连原始 URL 并提示用户，若仍失败再引导切换兄弟片源。
  - 播放页头部新增「收藏 / 已收藏」与「标记已看完」按钮；登录态挂载时请求 `GET /api/v1/me/cinema-progress/item` 与 `GET /api/v1/me/favorites?type=cinema`，每 ~10 秒及切集/切源/暂停时带 `expectedVersion` 写入 `PUT /api/v1/me/cinema-progress`（遇 409 时更新本地 `versionRef` 为服务端版本并按较新原则处理）；访客态（`me === null`）零 `/api/v1/me/**` 请求，继续使用 `localStorage` 续播。
- **`/me`（`Me.tsx`）**：
  - `SpaceChannel` 扩展为 `'anime' | 'cinema' | 'manga'`，支持 `?space=cinema`，提供与番剧/漫画一致的液态玻璃视觉卡片、继续观看、收藏（含在看/已看完筛选与取消收藏）与按日分组历史，点击直达 `/cinema/play?source=...&id=...&q=...&ep=...`。
- **`/settings`（`CinemaSourceAdmin.tsx`）**：
  - 在导入面板新增「远端订阅 / Base58」切换页签，支持订阅 URL 或粘贴 Base58 文本、`merge`/`replace` 模式、「预览解析（不入库）」与「确认导入」，结果清晰展示每条预览与被拒原因。

## Risks / Trade-offs

- **[Risk] 部分片源 CDN 对 `hls.js` 跨域（CORS）或 Referer 敏感，清单代理后分片直连仍可能报网络错** → Mitigation：播放页在代理模式触发 `onFatal` 时自动保留播放位置并尝试回退一次直连 URL，并始终保留一键关闭「去广告代理」开关与多源换源按钮。
- **[Risk] 极少数非标准 HLS 片源将正片按章节切分多个 `#EXT-X-DISCONTINUITY` 且跨目录存放** → Mitigation：仅当非主段块时长 ≤ 90 秒才判定为插播广告，并叠加「拟移除超过总时长 40% 或清零分片即自动中止」护栏，防止误删正片。
- **[Risk] 多实例部署未配置 `MANGASHELF_CINEMA_HLS_SECRET` 时，Master 清单签发的子清单 Token 路由到另一实例会验签失败** → Mitigation：在 `.env.example` 与部署说明中明确多实例需配置统一 `MANGASHELF_CINEMA_HLS_SECRET`；单机单实例零配置即可开箱使用随机密钥。
- **[Risk] V44 迁移修改 `favorites` 既有 `CHECK` 约束在存量库上可能因匿名约束名不同失败** → Mitigation：在迁移 SQL 中通过 `pg_constraint` 动态定位旧三选一约束名并删除，再用固定命名 `favorites_single_target_chk` 重建，并在真实 PostgreSQL 18 集成测试中验证全量 V1–V44 迁移。
- **[Risk] 远端订阅拉取响应慢或目标恶意跳转内网** → Mitigation：复用 `CinemaUriValidator` 逐跳防 SSRF 校验（最多 2 跳）、2 MiB 上限、10s 超时与独立 `cinema:subscription` 断路器，且严格在数据库事务外拉取与校验。

## Migration Plan

1. 后端发布前常规执行 Flyway `V44__cinema_favorites_and_progress.sql`（向后兼容：新增可空列与新表，存量 `favorites` 行全部满足新四选一 `CHECK`）。
2. 如多实例部署，在共享环境配置 `MANGASHELF_CINEMA_HLS_SECRET`（32+ 字符随机串）；单实例无需额外配置。
3. 回滚策略：前端开关默认可降级直连；若需回滚后端版本，新表 `cinema_watch_progress` 与 `favorites` 新增列不影响旧版查询（旧版仅过滤 `work_id` / `manga_id` / `catalog_item_id IS NOT NULL`）。

## 2026-12-06 实施与独立审计加固实测记录

- **数据库与生产代码**：完成 Flyway `V44__cinema_favorites_and_progress.sql`、`HlsTokenSigner`、`HlsPlaylistCleaner`、`CinemaHlsProxyService`、`Base58Codec`、`CinemaProgressController/Service/Repository`，扩展 `CinemaController`、`CinemaSourceController/Service`、`FavoriteRepository/Service/Controller`、`PersonalHistoryRepository`、`SecurityConfig`、`MangaShelfProperties`，以及前端 `api.ts`、`CinemaPlay.tsx`、`Me.tsx`、`CinemaSourceAdmin.tsx`（后端生产类增至 213 个，零新增第三方依赖）。
- **独立审计二次加固**：
  1. `HlsPlaylistCleaner` 补齐 RFC 8216 §5.2 无显式 `IV=` AES-128 序列号偏移保护（按 `origSeq` 动态追加 `IV=0x%032x`）与跨 `#EXT-X-DISCONTINUITY` 重置 `#EXT-X-MAP`；
  2. `Base58Codec` 增加 `O(1)` 字节下界预判与 `58^k` 幂次缓存，订阅 Base58 解码上限收敛至 `512 KiB`；
  3. `HlsTokenSigner` 增加 `ia`（`includeAdult`）标记，签发前做 `uriValidator.isSafe` 检查，上游非 429 的 4xx 响应不触发断路器，重定向解析异常消息脱敏；
  4. `SecurityConfig` 拦截外部 Bearer API Token 访问 `/api/v1/me/cinema-progress/**` 与 `/api/v1/me/favorites/**`；
  5. `CinemaProgressRepository` 改用单次 `RETURNING` 消除并发删除竞态，换集时不再沿用旧集 `duration_ms`；
  6. `CinemaPlay.tsx` 修复 `?ep=` 切集回弹锁死、登录态双拉取闪断与进度并发自冲突，并补齐页面卸载落盘。
- **验证结果**：详见 [docs/validation/add-cinema-section-phase2.md](../../../docs/validation/add-cinema-section-phase2.md)——Java 25 全量测试 **237/237**（含 ArchUnit `10/10`、`37+27` 路由契约、真实 PostgreSQL 18 `V1–V44` `CinemaPhase2IT`）、前端构建 `3.78s`、`openspec validate --all --strict` **16/16** 全部通过。
