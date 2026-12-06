## 1. 数据库迁移、配置与共享设施准备

- [x] 1.1 新增 Flyway 迁移 `server/src/main/resources/db/migration/V43__cinema_sources.sql`，创建 `cinema_sources` 表、索引及数据库级 `CHECK` 约束（`source_key`、`api_url`、`detail_url`、`priority`、`last_status`、`last_latency_ms`）
- [x] 1.2 在 `MangaShelfProperties`、`application.yml` 与 `.env.example` 新增可选 `mangashelf.cinema.*` 配置（`douban-proxy`、`tmdb-api-key`、`tmdb-proxy`、`source-timeout-ms`、`search-timeout-ms`、`max-concurrency`）
- [x] 1.3 将 `com.mangashelf.external.anime.CoverResponseSupport` 上提为 `public final class com.mangashelf.external.provider.CoverResponseSupport`，更新 `ExternalCatalogController` 与 `BangumiController` 引用并保持零行为回归
- [x] 1.4 更新 `ArchitectureRulesTest` 规则 10，在 `external` 严格分层 DAG 中登记平级子包 `cinema`（`cinema -> provider`，与 `anime`/`manga`/`discovery` 零互引）

## 2. 影视片源仓储、SSRF 校验与管理端接口

- [x] 2.1 在 `com.mangashelf.external.cinema` 实现 `CinemaUriValidator`（基于 `CoverCacheService.isSafePublicHttpUri`，叠加拒绝 `userInfo`、CGNAT `100.64.0.0/10` 与 IPv6 ULA `fc00::/7`）与 `CinemaSource` / `CinemaSourceRepository`（显式 Spring JDBC）
- [x] 2.2 实现 `MacCmsClient`（基于 `ExternalHttpClients` + `Redirect.NEVER` 手动最多 2 跳逐跳 SSRF 校验 + 2 MiB 响应上限 + `ProviderResilienceGuard` 按 `cinema:<sourceKey>` 隔离），支持 `ac=list` 测活与分类读取、`ac=videolist&t=&pg=` 最新更新分页、`ac=videolist&wd=` 搜索与 `ac=detail&ids=` 详情拉取及 `vod_play_from/vod_play_url` 线路解析（优先 `m3u8`、标注 `hls`/`mp4`/`embed`）
- [x] 2.3 实现 `CinemaSourceService` 与 `CinemaSourceController`（全部 `@AuthUser` + 管理员校验）：提供片源 CRUD、MoonTV `config.json`（`api_site`）`merge`/`replace` 批量导入（逐条 SSRF 校验与 `rejected` 报告）与导出、单源及批量并发测活持久化，并在任意写变更后失效检索、最新、分类与详情缓存

## 3. 三通道发现（片源最新 / 豆瓣 / 可选 TMDB）、安全海报代理与多源聚合检索

- [x] 3.1 实现 `DoubanCinemaClient` 与 `DoubanCinemaService`（走 `ExternalHttpClients.optionalHttpProxy` + `ProviderResilienceGuard("douban")` + `BoundedTtlCache`），提供电影/剧集标签列表、分页发现与严格正则白名单豆瓣海报代理（复用 `CoverCacheService.getOrFetch("douban", ...)` 与 `CoverResponseSupport`）
- [x] 3.2 实现 `TmdbCinemaClient` 与 `TmdbCinemaService`（兼容 v3 Key 与 v4 Bearer Token 且严禁凭据入日志，走 `ExternalHttpClients.optionalHttpProxy` + `ProviderResilienceGuard("tmdb")` + `BoundedTtlCache`），提供题材列表、趋势/热映/高分/题材年份多维发现分页及固定上游域名单段路径白名单海报代理（复用 `CoverCacheService.getOrFetch("tmdb", ...)` 与 `CoverResponseSupport`）；未配置 Key 时显式返回 503 `TMDB_NOT_CONFIGURED`
- [x] 3.3 实现 `CinemaAggregationService` 与 `CinemaController`（全部公开只读）：提供 `capabilities` 能力声明、启用片源摘要（默认过滤 `is_adult=true`）、片源实时分类与最新更新分页、受控并发多源搜索（虚拟线程 + 并发上限 + 单源 4s / 总预算 6s + 局部故障容错 + 相关性/M3U8/优先级/延迟综合排序 + 5 分钟有界缓存）及已启用片源详情解析（禁用或未知源返回 404）

## 4. 前端三通道影视专区、多源聚合播放页与站点管理界面

- [x] 4.1 扩展 `web/src/api.ts` 与 `web/src/App.tsx`：新增影视能力声明、片源最新、豆瓣、TMDB、多源聚合及管理端类型与请求方法；顶栏与移动端悬浮导航新增「影视（`/cinema`）」入口，注册懒加载路由 `/cinema` 与 `/cinema/play` 并更新页面标题规则
- [x] 4.2 实现 `web/src/pages/Cinema.tsx`（及配套样式）：三通道切换（片源最新 / 豆瓣热榜 / TMDB 片库[按 `tmdbEnabled` 显示]）、各通道对应筛选与分页、豆瓣/TMDB 代理海报与统一 `3:4` 兜底骨架屏、顶部多源并发关键词搜索与单源状态/耗时展示、零片源友好引导（管理员快捷入口）
- [x] 4.3 实现 `web/src/pages/CinemaPlay.tsx`：复用 `<Player />` 播放 HLS/MP4 直链，并排提供多片源切换栏（保留集序与播放时间点）、线路与正/倒序选集网格、`onFatal` 显式报错与切源兜底、`embed` 源友好降级及 `localStorage` 本地续看进度（有界 LRU）
- [x] 4.4 扩展 `web/src/pages/Settings.tsx` 站点管理中心（支持 `?tab=admin` 直达）：新增影视片源管理区块，支持单条增删改启停、粘贴 MoonTV `config.json` 一键批量导入（含明细展示）、导出及单源/全量实时测活

## 5. 测试、独立复核与验证报告

- [x] 5.1 编写单元测试与契约测试：`CinemaUriValidator` / SSRF 重定向拦截、`MacCmsClient` 分类/最新/线路解析与多源部分故障超时聚合、`TmdbCinemaService`（含未配 Key 503 与路径白名单海报拦截）、`DoubanCinemaService` 白名单拦截、MoonTV 导入导出与权限校验、`CinemaControllerRoutesContractTest`（锁定全部公开与管理员路由及鉴权分组）
- [x] 5.2 在真实 PostgreSQL 18 环境运行 Flyway `V43` 迁移与数据库约束/CRUD/导入测活集成测试，执行全量后端测试（含 `ArchitectureRulesTest` 与既有 37 路由契约）、`npm --prefix web run build` 与真实豆瓣联调验证
- [x] 5.3 撰写验证记录 `docs/validation/add-cinema-section-phase1.md` 并完成 `openspec validate --all --strict --no-interactive`
