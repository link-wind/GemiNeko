## Why

当前 GemiNeko（MangaShelf）已形成完整的番剧追更与跨源漫画体验，但缺少面向**电影、电视剧、综艺与纪录片**的影视消费入口；现有番剧目录与 Bangumi 仅覆盖二次元新番，无法直接承载真实影视发现与多片源播放。同时，仅依赖单一豆瓣热榜存在新片与海外剧更新偏慢、筛选维度有限、偶发风控及“榜上有片但片源搜不到”的落空问题。因此借鉴开源影视聚合方案（MoonTV / LibreTV / ZyPlayer）并升级为**三通道互补发现（片源实时最新 + 豆瓣热榜 + 可选 TMDB 片库）+ 兼容 MoonTV `config.json` 的 MacCMS V10 多源并发聚合播放**架构，在不污染现有番剧目录、收藏表与 ArchUnit 架构边界的前提下，一次性扎实落地影视专区 **Phase 1 核心闭环**。

## What Changes

- **独立影视数据与模块子包**：
  - 新增数据库迁移 `V43__cinema_sources.sql`，建立独立表 `cinema_sources`（含 `source_key`、`name`、`api_url`、`detail_url`、`is_adult`、`enabled`、`priority` 及最近测活状态/延迟/错误信息与数据库级 `CHECK` 约束），不修改现有 `external_sources`、`favorites` 及 5 张进度表结构。
  - 在 `com.mangashelf.external` 下新增第 5 个平级子包 `com.mangashelf.external.cinema`（严格单向依赖 `external.provider`，与 `anime`、`manga`、`discovery` 及 `seo` 零互引），同步升级 `ArchitectureRulesTest` 规则 10，并提取 `CoverResponseSupport` 至 `external.provider` 复用 ETag/304 响应逻辑。
- **三通道互补发现与安全海报代理**：
  - **通道 1：片源实时最新（零 Key、分钟级最新、所见即播）**：直接基于已启用 MacCMS V10 片源拉取实时分类目录（`ac=list`）与分类/全量最新更新分页（`ac=videolist`），点开即可直接进入播放页并联动切换兄弟片源。
  - **通道 2：豆瓣权威热榜（零 Key、默认开箱即用）**：服务端通过 `ExternalHttpClients`（支持可选 `MANGASHELF_DOUBAN_PROXY`）与 `ProviderResilienceGuard("douban")` 拉取电影/剧集标签与热榜分页，并提供严格域名/路径白名单的豆瓣海报防盗链代理（复用 `CoverCacheService` 磁盘缓存、单飞合并与防 SSRF 校验）。
  - **通道 3：TMDB 全球片库发现（可选增强）**：配置免费 `MANGASHELF_TMDB_API_KEY`（兼容 v3 Key 与 v4 Bearer Token，另支持可选 `MANGASHELF_TMDB_PROXY`）后自动解锁全球每周趋势、院线热映/热播剧、高分榜及按题材/年份/排序的无限翻页发现，并提供严格路径白名单的 TMDB 海报代理；未配置 Key 时通过能力查询显式上报 `tmdbEnabled=false`，前端自动隐藏该通道，直调接口显式返回 503，不静默伪造数据。
- **兼容 MoonTV `config.json` 的影视片源管理（仅管理员）**：
  - 提供 `/api/v1/admin/cinema/sources` 全套 CRUD、MoonTV `config.json`（`api_site`）批量导入（`merge`/`replace` 模式与逐条 SSRF 校验报告）与导出、单源及批量实时测活（回写 `last_status` / `last_latency_ms` / `last_error`）。
  - 仓库不内置第三方灰色片源地址；所有外部片源均由站点管理员自主导入与管理。
- **MacCMS V10 多源并发聚合搜索与多线路详情**：
  - 提供公开只读接口：能力与启用片源摘要、多源并发聚合搜索（受控并发、单源 4s / 总预算 6s、按 `cinema:<sourceKey>` 独立熔断、默认过滤 `is_adult=true` 源、返回单源耗时/状态与匹配相关性排序）以及单源详情解析（优先 `m3u8` 线路、标记 `hls` / `mp4` / `embed`）。
  - 所有对外片源请求走 `ExternalHttpClients` 统一工厂与逐跳 SSRF 校验（最多 2 跳），严禁向私网/环回/元数据地址发起请求；所有模型/外部接口 Key 严禁出现在日志或公开响应中（DESIGN 第 19 节）。
- **Web 影视专区与站点管理入口**：
  - 新增 `/cinema`（三通道切换：片源最新 / 豆瓣热榜 / TMDB 片库[按配置解锁] + 多源关键词搜索结果视图）与 `/cinema/play`（复用 `<Player />` 实现 HLS/MP4 直连播放、多源换源列表、选集网格、播放失败切源提示与本机 `localStorage` 续看进度）。
  - 顶栏与移动端悬浮导航增加「影视（`/cinema`）」入口；访客免登录可浏览与播放公开影视内容（对齐 DESIGN 第 3.1/3.2 节）。
  - 在 `/settings`「站点管理中心」新增影视片源管理面板（支持粘贴 MoonTV `config.json` 一键导入、导出、启停、成人标记、优先级编辑与一键测活）。

## Capabilities

### New Capabilities
- `cinema`: 影视专区 Phase 1 后端能力，涵盖三通道发现（MacCMS 片源实时最新、豆瓣电影/剧集热榜、可选 TMDB 全球趋势与多维发现）及严格白名单海报安全代理、兼容 MoonTV `config.json` 的片源持久化管理与测活、多源并发聚合搜索与线路解析，以及全链路防 SSRF、熔断隔离与模块化架构约束。

### Modified Capabilities
- `web-ui`: 顶栏与移动导航新增「影视（`/cinema`）」主入口，新增 `/cinema` 三通道发现与多源搜索页、`/cinema/play` 多源聚合播放页及 `/settings` 管理员影视片源配置面板，保持液态玻璃视觉体系、移动端响应式与访客免登录只读边界。

## Impact

- **数据库**：新增 `server/src/main/resources/db/migration/V43__cinema_sources.sql`（`cinema_sources` 表与索引/约束）；不改动现有表结构。
- **后端模块**：
  - 新增 `com.mangashelf.external.cinema`（Controller / Service / Client / Repository / DTO，含 `DoubanCinemaClient`、`TmdbCinemaClient`、`MacCmsClient`）；
  - `com.mangashelf.external.anime.CoverResponseSupport` 上提为 `com.mangashelf.external.provider.CoverResponseSupport` 供 `anime` 与 `cinema` 共用；
  - `MangaShelfProperties` 与 `application.yml` / `.env.example` 新增可选 `mangashelf.cinema.*` 配置（`douban-proxy`、`tmdb-api-key`、`tmdb-proxy`、超时与并发参数）；
  - `ArchitectureRulesTest` 规则 10 登记 `cinema` 平级子包；现有 `ExternalControllerRoutesContractTest`（37 条动画/榜单路由）不受影响，新增 `CinemaControllerRoutesContractTest` 锁定影视端点与鉴权分组。
- **前端代码**：`web/src/App.tsx`、`web/src/api.ts`、`web/src/pages/Cinema.tsx`、`web/src/pages/CinemaPlay.tsx`、`web/src/pages/Settings.tsx` 及配套样式。
- **非目标（留待 Phase 2+）**：`.m3u8` 广告切片清洗代理、服务端影视收藏与 `favorites`/个人空间历史整合、Base58 远端订阅拉取、全量后台影视同步建库。
