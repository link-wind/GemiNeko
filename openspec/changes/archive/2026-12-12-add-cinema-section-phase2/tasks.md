## 1. 数据库迁移与配置准备

- [x] 1.1 新增 Flyway 迁移 `server/src/main/resources/db/migration/V44__cinema_favorites_and_progress.sql`：扩展 `favorites` 表支持第 4 类目标 `cinema`（动态替换四选一 `CHECK` 约束与部分唯一索引 `favorites_cinema_key`），并新建 `cinema_watch_progress` 表与最近观看索引（不建对 `cinema_sources` 的级联外键）
- [x] 1.2 在 `MangaShelfProperties`、`application.yml` 与 `.env.example` 新增可选 `mangashelf.cinema.hls-token-secret`（`MANGASHELF_CINEMA_HLS_SECRET`，未配置时进程内生成随机 256-bit 密钥且绝不记入日志）
- [x] 1.3 更新 `SecurityConfig`，确保未登录访客写 `/api/v1/me/cinema-progress/**` 与 `/api/v1/me/favorites/**` 时返回 `401 UNAUTHENTICATED`，且管理端远端订阅端点继续拦截普通用户与受限 Bearer API Token

## 2. 受控 .m3u8 广告切片清洗清单代理

- [x] 2.1 实现 `HlsTokenSigner`：支持基于 HMAC-SHA256 的紧凑子清单 Token 签发与常量时间验签，内置过期时间（2 小时）与嵌套深度上限（`depth <= 2`）
- [x] 2.2 实现 `HlsPlaylistCleaner`：支持 Master Playlist 子清单重写与 Media Playlist 绝对 URL 化（含 `#EXT-X-KEY` / `#EXT-X-MAP` / `#EXT-X-MEDIA` 上下文保持）、SCTE-35 与 `#EXT-X-DISCONTINUITY` 保守广告段清洗、以及「超过总时长 40% 或清零分片自动回退原清单」防误删护栏
- [x] 2.3 实现 `CinemaHlsProxyService` 并在 `CinemaController` 暴露 `GET /api/v1/cinema/hls/playlist` 与 `GET /api/v1/cinema/hls/variant`：绑定已启用数据库片源、逐跳防 SSRF 重定向（最多 2 跳）、`2 MiB` 响应体上限、`ProviderResilienceGuard("cinema:hls:" + sourceKey)` 独立熔断，响应头输出 `X-Cinema-Ad-Removed` 与 `X-Cinema-Ad-Duration-Sec`

## 3. 服务端影视收藏与观看进度整合

- [x] 3.1 扩展 `com.mangashelf.library` 的 `FavoriteRepository`、`FavoritesService` 与 `FavoritesController`：支持 `cinema` 类型收藏增删、`WATCHING`/`COMPLETED` 状态切换、`?type=cinema` 筛选及安全 `coverUrl` 校验，保持既有返回字段向前兼容且零跨模块 Java 依赖
- [x] 3.2 扩展 `PersonalHistoryRepository`：在 `/api/v1/me/history` 与 `/api/v1/me/continue` 中聚合 `cinema_watch_progress` 输出 `type = "cinema-watch"`（附带 `source`、`vodId`、`lineIndex`、`ordinal`、`positionMs`、`durationMs`）
- [x] 3.3 在 `com.mangashelf.external.cinema` 新增 `CinemaProgressRepository`、`CinemaProgressService` 与 `CinemaProgressController`（`/api/v1/me/cinema-progress` 及 `/item` 单条查询/删除），严格实现 `expectedVersion` 乐观锁与 `409 PROGRESS_CONFLICT`（`details.current` 快照）

## 4. 远端订阅与 Base58 一键预检/导入

- [x] 4.1 实现纯 Java `Base58Codec`（Bitcoin 字母表，零第三方依赖，2 MiB 输入/输出硬上限与显式 `400 INVALID_BASE58` 报错）
- [x] 4.2 扩展 `CinemaSourceService` 与 `CinemaSourceController` 新增 `POST /api/v1/admin/cinema/sources/import-subscription`：支持远端公网订阅 URL（防 SSRF 最多 2 跳重定向、2 MiB 上限、10s 超时、`ProviderResilienceGuard("cinema:subscription")`、日志脱敏）与直接粘贴 Base58/JSON 文本，支持 `dryRun=true` 预检明细与 `dryRun=false` 事务外校验提交并失效缓存

## 5. Web 前端全链路集成

- [x] 5.1 扩展 `web/src/api.ts`：补充影视去广告清单 URL 构造、影视收藏与状态 API、服务端影视进度 API（含 409 冲突解析）以及管理端远端订阅/Base58 预检与导入 API
- [x] 5.2 升级 `web/src/pages/CinemaPlay.tsx`：接入 HLS「去广告代理」开关与过滤反馈（失败自动降级一次直连再引导换源）、收藏与「标记已看完」控件（访客原地提示登录不强跳）、登录态服务端进度双向同步与 409 冲突处理（访客保持零 `/api/v1/me/**` 请求）
- [x] 5.3 升级 `web/src/pages/Me.tsx`：将个人空间扩展为「番剧空间 / 影视空间 / 漫画空间」三频道（`?space=cinema`），完整呈现影视继续观看、收藏（在看/已看完/取消收藏 Toast）与按日分组观看历史并支持直达 `/cinema/play` 续播
- [x] 5.4 升级 `web/src/components/CinemaSourceAdmin.tsx`：在导入面板新增「远端订阅 / Base58」模式，支持先「预览解析（dryRun）」查看待新增/更新/被拦截明细，再一键确认导入

## 6. 关键逻辑测试、真实 PostgreSQL 验证与独立评审

- [x] 6.1 补齐单元测试：覆盖 `HlsPlaylistCleaner`（不连续广告清洗、KEY 保持、Master 重写、40% 防误删回退）、`HlsTokenSigner`（签名/篡改/过期/深度越界）、`Base58Codec`（合法/非法/超限）以及 `CinemaControllerRoutesContractTest` 新增路由契约锁定
- [x] 6.2 补齐真实 PostgreSQL 18 集成测试（`CinemaPhase2IT`）：验证 `V44` 四选一 `favorites` 约束与部分唯一索引、影视收藏与状态切换、影视进度 `expectedVersion` 与 `409 PROGRESS_CONFLICT`、`/api/v1/me/history` 与 `/continue` 聚合、访客 401 / 普通用户与 Bearer Token 403、以及远端订阅 `dryRun` 与防 SSRF 拦截
- [x] 6.3 执行全量后端测试（含 ArchUnit 10/10 架构门禁）、`npm --prefix web run build`、`openspec validate --all --strict --no-interactive` 与独立代码评审，补齐实测记录至 `docs/validation/add-cinema-section-phase2.md`
