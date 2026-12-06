## Context

参见 [proposal.md](proposal.md)（Why / What Changes）与 [specs/cinema/spec.md](specs/cinema/spec.md)、[specs/web-ui/spec.md](specs/web-ui/spec.md)。

现有仓库架构约束（以 [docs/DESIGN.md](../../../../docs/DESIGN.md) 与 [ADR-001](../../../../docs/adr/ADR-001-modular-monolith-and-ownership.md) 为准）：
- 单一 Java 25 / Spring Boot 4.1.2 工程（显式 Spring JDBC + Flyway `V1–V42`），ArchUnit `10/10` 零例外门禁要求：全仓统一通过 `ExternalHttpClients` 创建 `HttpClient`、Controller 禁直连 `JdbcTemplate`、零跨模块直连 `*Repository`、顶层模块严格 DAG、`external` 子包严格分层 DAG 且 `external` 与 `seo` 零互引；
- `ExternalControllerRoutesContractTest` 锁定了 5 个动画/榜单 Controller 的精确 37 条路由，不可修改其既有集合；
- 前端 `web/src/components/Player.tsx` 已实现按需懒加载 `hls.js` + MP4 播放 + 跨域失败无感降级，与番剧业务解耦，可直接复用；
- `external.provider.CoverCacheService` 已具备磁盘持久化、单飞合并、60 秒负缓存、5 MiB 字节上限与 `isSafePublicHttpUri` 公网防 SSRF 校验。

## Goals / Non-Goals

**Goals:**
- 在不侵入现有番剧表（`external_sources`、`external_catalog_items`）、收藏/进度表（`favorites` 及 5 张进度表）及既有 37 路由契约的前提下，交付独立、可运维、访客免登录可用的影视专区 Phase 1。
- 通过「**片源最新（所见即播）+ 豆瓣热榜（零 Key 口碑）+ 可选 TMDB 片库（全球最新最全多维筛选）**」三通道互补发现，彻底解决单一豆瓣数据源更新偏慢、海外新剧少、筛选维度少及搜不到片源的痛点。
- 复用现有基础设施（`ExternalHttpClients`、`ProviderResilienceGuard`、`CoverCacheService`、`BoundedTtlCache`、前端 `<Player />`），保持模块化边界与安全红线（DESIGN 第 19 节）。
- 兼容社区广泛使用的 MoonTV `config.json`（`api_site`）片源清单格式，实现零硬编码灰色源、管理员秒级导入与实测测活。

**Non-Goals:**
- 不做 `.m3u8` 服务端代理与广告切片清洗重写（Phase 2）。
- 不修改 `favorites` 三目标 `CHECK` 约束与 `PersonalHistoryRepository`（Phase 1 播放页采用浏览器本地 `localStorage` 续看；服务端影视收藏/历史留待 Phase 2）。
- 不做 Base58 远端订阅拉取或后台全量定时采集同步建库（影视片源以实时并发聚合 + 短期 TTL 缓存为主，避免拉垮数据库与存储容量）。
- 不做自托管视频转码或通用插件框架。

## Decisions

### 决策 1：包归属选型 `com.mangashelf.external.cinema`（而非新增顶层模块）
- **方案**：在 `com.mangashelf.external` 下新增第 5 个平级子包 `com.mangashelf.external.cinema`，依赖关系严格限定为 `cinema -> provider`，与 `anime`、`manga`、`discovery` 零互引；同步在 `ArchitectureRulesTest` 规则 10 中登记 `cinema` 并补充对称禁依赖断言。
- **对比备选**：设为顶层模块 `com.mangashelf.cinema` 会触发规则 6/7 的额外跨模块封装，且需要把 `CoverCacheService`、`BoundedTtlCache`、`FastPlaybackResolver` 从 `external.provider` 上提或复制。放入 `external.cinema` 与 `anime`、`manga` 形成完全对称的三域外部内容子包结构，直接复用 `external.provider` 底层能力且不破坏既有模块划分。
- **配套小重构**：将 `com.mangashelf.external.anime.CoverResponseSupport`（50 行纯静态 ETag/304 响应工具）上提为 `public final class com.mangashelf.external.provider.CoverResponseSupport`，`anime` 与 `cinema` 共用，消除重复代码。

### 决策 2：独立建表 `V43__cinema_sources.sql`（不复用 `external_sources`）
- **表结构 `cinema_sources`**：
  ```sql
  CREATE TABLE cinema_sources (
      id              uuid        PRIMARY KEY,
      source_key      varchar(64) NOT NULL UNIQUE,
      name            varchar(120) NOT NULL,
      api_url         text        NOT NULL,
      detail_url      text        NOT NULL DEFAULT '',
      is_adult        boolean     NOT NULL DEFAULT false,
      enabled         boolean     NOT NULL DEFAULT true,
      priority        integer     NOT NULL DEFAULT 100,
      last_checked_at timestamptz,
      last_status     varchar(16) NOT NULL DEFAULT 'UNKNOWN',
      last_latency_ms integer,
      last_error      text        NOT NULL DEFAULT '',
      created_at      timestamptz NOT NULL DEFAULT now(),
      updated_at      timestamptz NOT NULL DEFAULT now(),
      CONSTRAINT chk_cinema_source_key CHECK (source_key ~ '^[a-z0-9][a-z0-9_-]{0,63}$'),
      CONSTRAINT chk_cinema_source_api_url CHECK (api_url ~ '^https?://'),
      CONSTRAINT chk_cinema_source_detail_url CHECK (detail_url = '' OR detail_url ~ '^https?://'),
      CONSTRAINT chk_cinema_source_priority CHECK (priority >= 0 AND priority <= 10000),
      CONSTRAINT chk_cinema_source_last_status CHECK (last_status IN ('UNKNOWN', 'OK', 'FAILED')),
      CONSTRAINT chk_cinema_source_latency CHECK (last_latency_ms IS NULL OR last_latency_ms >= 0)
  );
  CREATE INDEX idx_cinema_sources_enabled_priority
      ON cinema_sources (enabled, is_adult, priority ASC, created_at ASC);
  ```
- **理由**：`external_sources` 为动画 Kazumi 规则源与番剧目录同步源设计（无 `source_key`/`is_adult`/`priority`/测活字段），且 `/api/v1/external-sources` 契约已被锁定；独立 `cinema_sources` 职责纯粹、约束全部下沉数据库，不污染番剧同步逻辑。

### 决策 3：全链路 SSRF 防护、凭据隔离与白名单海报代理
- **SSRF 防护**：
  1. 在 `com.mangashelf.external.cinema` 内实现 `CinemaUriValidator`（默认实现基于 `CoverCacheService.isSafePublicHttpUri`，叠加拒绝 `userInfo != null`、拒绝 CGNAT `100.64.0.0/10` 与 IPv6 ULA `fc00::/7`；支持测试期包内注入受控验证器连接本机测试 HTTP Server，生产 Bean 不可关闭）。
  2. MacCMS HTTP 请求统一使用 `ExternalHttpClients.client(connectTimeout, HttpClient.Redirect.NEVER)`，由 `MacCmsClient` 手动处理最多 2 跳 301/302/307/308，**每一跳在发起前均重新执行 `CinemaUriValidator` 校验**；单响应体上限 2 MiB，防止畸形大包打爆堆内存。
- **双白名单海报代理（零任意 URL 代理面）**：
  1. **豆瓣海报代理 `GET /api/v1/cinema/douban-poster?url=...`**：仅放行严格匹配 `^https://img[1-9]\.doubanio\.com/view/photo/[A-Za-z0-9_/-]+\.(jpg|jpeg|png|webp)$`（无 `..`、无 query/fragment）且通过 `CinemaUriValidator` 的地址，经 `CoverCacheService.getOrFetch("douban", sha256(url), ...)` + `Referer: https://movie.douban.com/` 与 `CoverResponseSupport.serveCover(...)` 输出 ETag / 304。
  2. **TMDB 海报代理 `GET /api/v1/cinema/tmdb-poster?path=...`**：固定上游前缀 `https://image.tmdb.org/t/p/w500`，`path` 参数仅允许单段合法文件名 `^/[A-Za-z0-9_-]+\.(jpg|jpeg|png|webp)$`（彻底杜绝域名伪造与路径穿越），走 `MANGASHELF_TMDB_PROXY` 可选代理并经 `CoverCacheService.getOrFetch("tmdb", sha256(path), ...)` + `CoverResponseSupport` 输出，解决国内浏览器无法直连 TMDB 图床的问题。
  3. MacCMS 返回的 `vod_pic` 由浏览器以 `referrerPolicy="no-referrer"` 直接加载，失败时展示统一 `3:4` 首字占位，服务端不开放任意图床代理。
- **凭据脱敏（DESIGN 第 19 节）**：`MANGASHELF_TMDB_API_KEY` 仅存于服务端环境变量；兼容 v4 JWT Read Access Token（含 `.` 时通过 `Authorization: Bearer` 传递）与 v3 API Key（仅拼于出站请求且严禁打印完整 URI、异常消息或响应体到日志）。

### 决策 4：三通道发现与多源并发聚合契约
- **配置项（`MangaShelfProperties.Cinema`，`application.yml` & `.env.example`）**：
  - `mangashelf.cinema.douban-proxy`（`MANGASHELF_DOUBAN_PROXY`，默认空）
  - `mangashelf.cinema.tmdb-api-key`（`MANGASHELF_TMDB_API_KEY`，默认空；非空即开启 TMDB 通道）
  - `mangashelf.cinema.tmdb-proxy`（`MANGASHELF_TMDB_PROXY`，默认空）
  - `mangashelf.cinema.source-timeout-ms`（默认 `4000`）
  - `mangashelf.cinema.search-timeout-ms`（默认 `6000`）
  - `mangashelf.cinema.max-concurrency`（默认 `8`）
- **能力探测与发现接口（`CinemaController`，全部公开只读）**：
  - `GET /api/v1/cinema/capabilities` → `{ doubanEnabled: true, tmdbEnabled, enabledSourceCount, defaultChannel }`（`defaultChannel`：有启用源时可默认 `latest`，否则有 TMDB 时 `tmdb`，否则 `douban`）。
  - **通道 1：片源最新**：
    - `GET /api/v1/cinema/sources?includeAdult=false` → 已启用非成人片源摘要列表。
    - `GET /api/v1/cinema/sources/{sourceKey}/categories` → 拉取 `{apiUrl}?ac=list&pg=1` 中的 `class` 分类数组，缓存 6 小时（禁用/未知源返 404，默认拒绝成人源）。
    - `GET /api/v1/cinema/sources/{sourceKey}/latest?typeId=&page=1` → 拉取 `{apiUrl}?ac=videolist&pg={page}[&t={typeId}]`，缓存 5 分钟，直接返回可播卡片元数据（含 `vodId`、`remarks`、`episodeCount`、`hasM3u8`）。
  - **通道 2：豆瓣发现**：
    - `GET /api/v1/cinema/douban/tags?type=movie|tv` → 上游 `https://movie.douban.com/j/search_tags`，缓存 6 小时。
    - `GET /api/v1/cinema/douban/discover?type=movie|tv&tag=热门&sort=recommend|time|rank&page=1&limit=20` → 上游 `https://movie.douban.com/j/search_subjects`，缓存 30 分钟，走 `ProviderResilienceGuard("douban")`，失败显式 503。
    - `GET /api/v1/cinema/douban-poster?url=...` → 严格白名单代理。
  - **通道 3：可选 TMDB 发现**：
    - `GET /api/v1/cinema/tmdb/genres?type=movie|tv` → 上游 `/3/genre/{type}/list?language=zh-CN`，缓存 24 小时；未配 Key 返回 503 `TMDB_NOT_CONFIGURED`。
    - `GET /api/v1/cinema/tmdb/discover?type=movie|tv&feed=trending|now_playing|on_the_air|top_rated|discover&genre=&year=&sort=popularity|rating|date&page=1` → 走 `ProviderResilienceGuard("tmdb")` 与 30 分钟缓存；评分排序自动附加 `vote_count.gte=100` 防刷分噪声；海报路径统一改写为 `/api/v1/cinema/tmdb-poster?path=...`；未配 Key 显式返 503。
    - `GET /api/v1/cinema/tmdb-poster?path=...` → 固定域名单段路径白名单代理。
- **多源并发搜索与详情接口（`CinemaController`）**：
  - `GET /api/v1/cinema/search?q=<keyword>&sources=<optional csv>&includeAdult=false`：虚拟线程 + `Semaphore(maxConcurrency)` 并发请求目标启用源 `{apiUrl}?ac=videolist&wd={encoded}`，单源 4s 超时 + 总预算 6s，按 `cinema:<sourceKey>` 独立断路，部分源故障仍返回健康源聚合结果与完整 `sourceStatuses`，按 `titleMatchScore > hasM3u8 > priority > latencyMs` 排序，5 分钟有界缓存。
  - `GET /api/v1/cinema/sources/{sourceKey}/items/{vodId}`：校验已启用源（否则 404），拉取 `{apiUrl}?ac=detail&ids={vodId}`，拆解 `$$$`/`#`/`$`，通过 `FastPlaybackResolver.directVideoKind` 标注 `hls`/`mp4`/`embed`，置顶 `m3u8` 线路，10 分钟有界缓存。
- **管理员片源接口（`CinemaSourceController`，全部 `@AuthUser` + 管理员校验）**：
  - `GET / POST / PUT /{id} / DELETE /{id}` on `/api/v1/admin/cinema/sources`
  - `POST /api/v1/admin/cinema/sources/import-moontv`（支持 `merge`/`replace`，逐条 SSRF 校验并输出 `{ imported, updated, skipped, deleted, rejected }`）
  - `GET /api/v1/admin/cinema/sources/export-moontv`
  - `POST /api/v1/admin/cinema/sources/{id}/check` 与 `POST /api/v1/admin/cinema/sources/check-all`
  - 任意片源变更操作后统一清空 `CinemaAggregationService` 的搜索、最新、分类与详情缓存。

### 决策 5：前端页面结构与播放器复用
- **导航与路由（`web/src/App.tsx`）**：
  - `NAV_ENTRIES`：`番剧 (/)`、`影视 (/cinema)`、`漫画 (/manga)`、`索引 (/index)`、`时刻表 (/schedule)`；新增懒加载路由 `/cinema` 与 `/cinema/play`（均访客公开）。
- **`Cinema.tsx`（`/cinema`）**：
  - 顶部搜索栏 + 三通道切换胶囊（**片源最新** · **豆瓣热榜** · **TMDB 片库** [仅 `capabilities.tmdbEnabled` 时渲染]）+ 管理员片源管理快捷入口（仅 `ADMIN` 可见）；
  - **片源最新视图**：横向片源切换胶囊（显示健康状态/延迟）+ 实时分类胶囊 + 卡片网格（点击直接进入 `/cinema/play?source=...&id=...&q=...` 秒播）+ 页码分页；0 片源时给出友好引导卡；
  - **豆瓣热榜视图**：电影/剧集切换 + 豆瓣标签 + 排序 + 分页，点击卡片直接触发 `?q=<title>` 多源聚合搜索；
  - **TMDB 片库视图**：电影/剧集切换 + 榜单模式（本周趋势 / 正在热映·热播 / 高分榜 / 多维筛选）+ 题材下拉 + 年份筛选 + 排序 + 分页，点击卡片直接触发 `?q=<title>` 多源聚合搜索；
  - **搜索结果视图（存在 `?q=` 时）**：顶部展示参与片源状态徽标（延迟/命中数/超时或熔断提示），卡片带片源标签、清晰度备注与 `M3U8` 标记，点击即进播放页。
- **`CinemaPlay.tsx`（`/cinema/play`）**：
  - 复用 `web/src/components/Player.tsx`（按需加载 `hls.js` / MP4），右/下方提供多片源切换列表（自动聚合兄弟源）与线路/选集网格（正/倒序、分段），切源尽量保留集数与毫秒时间点，`onFatal` 显式提示并支持一键/自动切下一可用片源，`embed` 线路友好降级外链；`localStorage['ms-cinema-progress:v1']`（100 条有界 LRU）支持刷新续播。
- **`Settings.tsx` 站点管理中心**：
  - 支持 `?tab=admin` 直达，新增「影视片源（MacCMS V10 / MoonTV）」管理面板（粘贴导入 + 导出 + 单条增删改启停/成人标记 + 单源/全量测活）。

## Risks / Trade-offs

- **[Risk] 豆瓣偶发限流/403 或国内环境直连 TMDB 不稳定** → 三通道彼此独立熔断（`douban` / `tmdb` / `cinema:<sourceKey>`）且均支持可选代理环境变量（`MANGASHELF_DOUBAN_PROXY` / `MANGASHELF_TMDB_PROXY`）；任一外部发现通道故障不影响其余通道与片源最新/搜索使用。
- **[Risk] 多个第三方 MacCMS 站点响应慢或超时拖垮并发搜索** → 严格受控并发（`Semaphore` 上限 8）、单源 4s 超时、总预算 6s，超时或故障源仅在 `sourceStatuses` 中标注而不阻塞健康源返回。
- **[Risk] TMDB API Key 通过 query 参数或错误栈泄漏到日志** → v4 JWT 优先走 `Authorization: Bearer`，v3 Key 仅在最终请求对象构建时附加；错误日志与异常信息严禁输出完整带 query 的 TMDB URI 或请求头。
- **[Risk] MacCMS 片源接口返回非标准字段或私网重定向** → 单响应体 2 MiB 上限、宽容解析字段、手动最多 2 跳逐跳执行 `CinemaUriValidator` 防 SSRF。
- **[Risk] Phase 1 观看进度仅存 `localStorage` 不跨设备同步** → 明确界定为 Phase 1 边界，避免提前侵入 `favorites` 与 `PersonalHistoryRepository`；Phase 2 统一整合服务端影视收藏与历史。

## Migration Plan

1. 应用 Flyway `V43__cinema_sources.sql`（纯新增表与索引，零停机、无既有表锁定）。
2. 回滚策略：如回退发布，前端路由与后端 `external.cinema` 可整体回退，`cinema_sources` 表无任何外键被其他表引用，不影响既有功能。

## 实施与实测补充记录（2026-12-06）

- 真实构建与测试结果：Java 25 全量测试 **230/230 通过**（含 `ArchitectureRulesTest` 10/10、`ExternalControllerRoutesContractTest` 37 路由、`CinemaControllerRoutesContractTest` 20 路由、`CinemaUnitTest` 6/6、`CinemaSourcesIT` 真实 PostgreSQL 18 `V43` 迁移与安全链路 2/2）；Python 单测 **4/4 通过**；前端 `npm --prefix web run build`（Vite `7.3.7`）零错误通过。
- 经独立只读评审闭环加固：
  1. `SecurityConfig` 与 `CinemaSourceController` 双层禁止受限 Bearer `TokenAuthentication` 访问 `/api/v1/admin/cinema/sources/**`，并对未登录访客无 CSRF 写请求统一返回 `401 UNAUTHENTICATED`；
  2. 新增 `BoundedBodyHandler` 纳入 `ProviderResilienceGuard` 覆盖完整响应体读超时与 2 MiB / 5 MiB 上限；`CinemaUriValidator` 补齐 IPv6 过渡/内嵌段、尾点剥离、`#fragment` 拦截与小写协议规范化；豆瓣/TMDB 海报代理命中磁盘缓存零 DNS，显式代理模式跳过本地 DNS 以兼容 fake-ip；
  3. `CinemaSourceService` 使用 `TransactionTemplate` 将 DNS 校验移出事务，提交后递增 `CinemaCache` 代际号清缓存；`CinemaAggregationService` 改用 `executor.submit` 支持超时真中断，且仅全部目标源成功时缓存搜索结果；
  4. 修复 `CinemaPlay.tsx` 在 React `<StrictMode>` 下多源切换锁死、切源残留旧源播放与切集进度覆盖竞态，并补充 `Player.tsx` 原生 MP4/HLS 加载失败触发 `onFatal`。
- 详细验证记录见 [docs/validation/add-cinema-section-phase1.md](../../../../docs/validation/add-cinema-section-phase1.md)。
