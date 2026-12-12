# 技术设计：影视推荐页重构与统一索引影视分支

> 本设计严格遵循 [docs/DESIGN.md](../../../docs/DESIGN.md) 与 [AGENTS.md](../../../AGENTS.md)，仅记录本次增量架构与交互决策，不重复已有设计文档。

## 1. 架构定位与零表变更边界

- **无新数据库表、无 Flyway 迁移、无新后端路由**：复用 Phase 1/2 已落地的影视发现接口（`/api/v1/cinema/capabilities`、`/tmdb/*`、`/douban/*`、`/sources/*`、`/search`）与服务端进度接口（`/api/v1/me/cinema-progress`）。
- **保持 37 + 27 条路由契约与 ArchUnit 边界不变**：所有改动严格收敛在 `com.mangashelf.external.cinema` 包内与前端 `web/src/` 中。

## 2. 后端增量设计：TMDB 宽屏剧照安全代理

### 2.1 `TmdbCinemaClient`
- `RawTmdbItem` 新增 `String backdropPath`，从 TMDB JSON 节点 `item.path("backdrop_path").asText("").trim()` 解析。
- 上游图片基础路径支持白名单尺寸解析：
  - 默认 `DEFAULT_IMAGE_ROOT = "https://image.tmdb.org/t/p"`；
  - `resolvePosterUri(String validatedPath, String validatedSize)` 拼接 `{imageRoot}/{validatedSize}{validatedPath}`；
  - 保留原有 6 参 / 7 参构造器及 1 参 `resolvePosterUri(String validatedPath)` 委托调用（若外部测试传入含 `/w500` 后缀的自定义 `imageBase`，自动兼容剥离尾部 `/w500` 以构造对应尺寸 URL，保证已有单测零回归）。

### 2.2 `TmdbCinemaService` 与 `CinemaController`
- 白名单常量：`ALLOWED_IMAGE_SIZES = Set.of("w500", "w1280")`。
- `normalizeImageSize(String rawSize)`：空值默认 `"w500"`；否则做 `trim().toLowerCase(Locale.ROOT)` 校验，不在白名单内显式抛出 `ApiException(400, "INVALID_IMAGE_SIZE", "size 仅支持 w500 或 w1280。")`，严禁透传任意尺寸片段或发起上游请求。
- 磁盘缓存隔离：`fetchPoster(String rawPath, String rawSize)` 的缓存键采用 `sha256Hex(safeSize + ":" + safePath)`（与原先 `w500` 区分或保持独立命名空间，避免同一路径在 `w500` 竖图与 `w1280` 宽图之间发生缓存串用）。
- `TmdbItem` 新增字段 `String backdropProxyUrl`：当 `backdropPath` 符合单段合法文件名正则 `POSTER_PATH_PATTERN` 时生成 `/api/v1/cinema/tmdb-poster?path=<encoded>&size=w1280`，否则返回空字符串 `""`。
- `CinemaController#tmdbPoster` 新增 `@RequestParam(required = false) String size`，默认缺省时行为与此前完全一致。

## 3. 前端视觉与信息架构设计（去 AI 味原则）

采用评审确定的 **「方案 A：站内延续 + 真剧照影院沉浸」**，遵循核心原则：**让电影画面负责制造氛围，让 GemiNeko 负责提供体验**。

### 3.1 统一站内体系与影视频道暖红 Token
- 保留全站真实顶栏、`BrandLogo`、`GemiNeko` 字标、容器宽度（`1344px`）与明暗双主题（用户手动选择的亮/暗主题不被强行覆盖）。
- 在 `web/src/styles/tokens.css` 新增克制的影视频道暖红 Token（与番剧青 `--accent`、漫画粉 `--rose` 并列）：
  - 亮色模式：`--cinema: #d92632`、`--cinema-hover: #be1e29`、`--cinema-soft: #fff1f2`、`--cinema-text: #b41824`、`--cinema-border: rgba(217, 38, 50, 0.26)`
  - 暗色模式：`--cinema: #e53945`、`--cinema-hover: #f04b56`、`--cinema-soft: rgba(229, 57, 69, 0.16)`、`--cinema-text: #ff8c94`、`--cinema-border: rgba(229, 57, 69, 0.34)`
- 红色仅承担高语义职责：影视频道选中态、继续观看进度条、极少量焦点点缀；Hero 主操作保持高对比纯白实心按钮（暗底遮罩上），绝不铺设伪红色 SVG 光晕、不替换站点 Logo、不堆砌角标。
- `SegmentedTabs` 扩展 `tone?: 'cyan' | 'rose' | 'crimson' | 'neutral'`，供统一索引页「影视」标签与影视切换控件复用。

### 3.2 `/cinema` 影视推荐首页信息架构
首屏与纵向浏览节奏收敛为 5 个清晰层次，杜绝重复的“标题 + 一排胶囊 + 等宽多标签卡片”模板公式：
1. **电影主视觉 Hero（440–500px 桌面高度，移动端自适应）**：
   - 数据优先级：若 `tmdbEnabled=true`，优先选取 TMDB 本周热门（电影/剧集聚合或电影趋势）中具备有效 `backdropProxyUrl` 的前 5 部高热度作品轮播；若某条目无宽屏图，或站点未配置 TMDB 时回退豆瓣热榜 / 片源最新，**严格沿用 `Home.tsx` 的「环境光背景 + 清晰竖海报」降级布局**，不拉伸裁切竖图。
   - 信息极简：左侧 36–42% 宽度覆盖平滑暗色文字遮罩，仅呈现片名（32–44px）、单行元数据（年份 · 题材 · 评分）、最多 2–3 行简介、2 个操作按钮（主操作「查找片源 / 立即播放」、次操作「简介与选源」）；右下角提供轻量轮播切图指示器，绝不显示「16:9 影院巨幕」「M3U8 去广告」「36 源」等文案。
2. **克制的工具条（轻量单行）**：
   - 紧凑的影视多源搜索输入框 + 「全部影视索引 →」（跳转 `/index?kind=cinema`）；当管理员登录且尚未配置片源时提供轻量配置入口。
3. **继续观看（真实历史驱动，无记录自动隐藏）**：
   - 已登录用户调用现有 `cinemaApi.listProgress(12)`；访客仅读取 `localStorage` 中已有的 `ms-cinema-progress:*` 续播缓存（零 `/api/v1/me/**` 请求）。
   - 展示宽幅卡片 + 底部细暖红进度条 + 片名 + 集数/剩余时间；悬停/键盘聚焦时浮现柔和播放图标，不常驻大圆形播放钮，不显示采集站名称角标。
4. **内容发现行（清晰视觉节奏）**：
   - **本周热门**：当 TMDB 可用时优先展示 TMDB 趋势（支持轻量切换「电影 / 剧集」或「豆瓣热榜」），使用清晰的排名与 2:3 / 3:4 真实海报比例（排名数字克制不与海报重叠裁切，且不与 `TOP 1` 角标重复）；
   - **近期剧集 / 院线口碑**（或豆瓣高分电影/热门剧集）：横向可滚动或整齐网格展示真实海报，卡片仅展示干净海报 + 片名 + 年份/评分，移除一切工程文案；
   - **片源刚上线**（仅在站点有已启用片源时展示）：默认选取首选健康片源的最新更新（提供简洁的片源下拉/切换，不展示毫秒测速数字），点击卡片直接进入 `/cinema/play` 播放。
5. **搜索模式与向后兼容**：
   - `/cinema?q=...` 保持完整的多源聚合搜索视图（展示聚合结果与可折叠的片源状态摘要）；
   - 若用户访问旧链接 `/cinema?channel=tmdb|douban|latest&...`（含显式筛选参数），前端支持平滑引导至 `/index?kind=cinema` 对应通道筛选（或直接兼容展示），确保不破坏既有书签。

### 3.3 原地详情与快速选源弹窗（`CinemaQuickPlayModal`）
- 在 `/cinema` 与 `/index?kind=cinema` 共用同一个模态层组件：
  - 点击 TMDB 或豆瓣作品卡片时原地打开，不丢失当前页面滚动位置与筛选条件；
  - 上半区：真实剧照/海报 + 片名（及原名）、年份、评分、题材、完整简介；
  - 下半区：自动并发调用 `cinemaApi.search(title)` 聚合可用片源：
    - 展示清晰状态机：搜索中骨架 → 有命中时突出 1 条**推荐播放线路**（优先含直连 `m3u8` 与标题高匹配），点击一键直达 `/cinema/play`；其余命中片源折叠/平铺在「切换线路」列表供按需挑选（并标注线路备注与是否直链）；
    - 无匹配时明确提示并提供「用原名/自定义关键词再搜」按钮；部分源超时时用轻量折叠提示说明，而非大面积监控面板；
    - 站点未配置任何片源时明确告知（管理员附带前往 `/settings` 入口）。
  - 支持 `Esc` 键、遮罩点击关闭与焦点管理。

### 3.4 `/index?kind=cinema` 统一索引影视分支
- `CatalogIndex.tsx` 将 `IndexKind` 扩展为 `'anime' | 'cinema' | 'manga'`：
  - 顶部 `SegmentedTabs` 顺序为 **番剧（`cyan`）/ 影视（`crimson`）/ 漫画（`rose`）**，右侧保留统一的 **网格 / 列表** 视图切换；
  - 筛选面板延续现有 `index-filter-panel card` 视觉语言，按数据源能力如实呈现筛选维度（URL 参数全量同步，支持刷新与前进后退）：
    - **数据源切换**（仅展示当前可用来源）：`TMDB 片库`（仅 `tmdbEnabled=true` 时显示，默认首选）、`豆瓣片单`、`片源片库`（仅 `enabledSourceCount > 0` 时显示）；
    - **TMDB 模式**：类型（电影 / 剧集）、榜单/浏览模式（热门趋势 / 院线或热播 / 高分 / 按条件发现）、题材（实时拉取 `/tmdb/genres`）、年份、排序（热度 / 评分 / 最新）；
    - **豆瓣模式**：类型（电影 / 剧集）、标签（实时拉取 `/douban/tags`）、排序（推荐 / 最新 / 高分）；
    - **片源片库模式**：片源选择、实时分类（`/sources/{key}/categories`）；
    - **关键词搜索栏**：提交后进入 `/cinema?q=...` 多源聚合检索（或在片源下支持快速定位）。
  - **高密度低干扰结果视图**：
    - 网格模式延续统一 3:4 响应式海报网格（`7→5→4→2`），卡片仅保留清晰海报 + 单行截断片名 + 年份/评分或更新备注；
    - 列表模式延续双栏紧凑横卡，展示海报、片名、简介/备注与操作入口；
    - 底部复用统一 `Pagination` 组件（豆瓣无总页数时提供上一页/下一页）。

## 4. 安全与隐私边界

- `GET /api/v1/cinema/tmdb-poster` 新增 `size` 参数严格限制在白名单 `{"w500", "w1280"}`，保持原有单段路径正则与防 SSRF 校验，绝不接受任意路径或任意上游域名。
- 访客访问 `/cinema` 与 `/index?kind=cinema` 保持零 `/api/v1/me/**` 请求，继续观看仅在本地缓存存在时读取 `localStorage`。
- 所有日志与前端界面不暴露 `MANGASHELF_TMDB_API_KEY` 或代理凭据。

## 5. 2026-12-12 实机体验反馈后的布局统一修订

用户在本地浏览器实机验收首版页面后反馈：**「界面做的不统一（如布局、容器宽、卡片风格与番剧/漫画割裂），且影视首页不需要继续观看」**。据此追加以下强制统一约束：

1. **容器宽度与骨架 100% 对齐 `Home.tsx` 与 `MangaIndex.tsx`**：
   - `/cinema` 改用 `<main className="home-page is-cinema">`（复用 `max-width: var(--container-max)` = `1680px`），删除此前 `1344px` 的 `.cinema-page` 与 `.index-page.is-cinema { max-width: 1344px; }` 覆盖，确保在「番剧 / 影视 / 漫画」以及索引三分支间切换零宽度跳动。
   - `/cinema` 首屏复用 `.hero-slide` 与右下角液态玻璃 `.hero-thumbs` 缩略图切换托盘，移除 Hero 下方孤立的 `.cinema-toolbar` 搜索条。
   - **移除 `/cinema` 首页的「继续观看」区块**，个人续播统一保留在 `/me?space=cinema`（与番剧首页、漫画首页结构一致）。
   - 主体采用与番剧/漫画首页完全对称的 4 段布局：**70/30 `.home-split-grid`（左侧 4×2 精选推荐网格 + 右侧 `.home-rank-card` 01–09 影视榜单） → `<CarouselRail>` 近期热映/口碑佳片 → 满宽 7 列 `<div className="card-grid">` 最近更新（片源刚上线） → 底部 `.card.home-explore-card` 热门题材探索**。
2. **统一海报卡片与索引筛选面板**：
   - 影视卡片全面复用 `.anime-poster-card` 结构（3:4 海报、左上角胶囊、右上角评分、底部渐变副信息、悬停居中圆形播放按钮、底栏单行标题 + `.apc-meta` + `.apc-genre`），在 `.is-cinema` 作用域下自然以影视频道暖红高亮。
   - `/index?kind=cinema` 与 `AnimeIndexPanel` / `MangaIndexPanel` 像素级对齐：激活胶囊使用暖红实底白字，年份改用统一 `.idx-chip` 胶囊，搜索框与「共 X 部 / 重置条件」收敛到最后一行 `.filter-row.filter-row-actions` 的 `.filter-search-inline`，加载态使用 14 张统一卡片骨架屏，列表模式使用统一 `.index-list-card.card`（`.chip` + 底部 `.mini` 操作按钮）。

## 6. 2026-12-12 影片详情页（`/cinema/detail`）与方案 A 统一跳转决策

用户要求为影片补齐完整详情页，并确认采用 **方案 A**：彻底移除快速选源弹窗，全站所有影视入口统一跳转 `/cinema/detail`（与番剧 `/catalog/:id`、漫画 `/manga-ext/:id` 交互完全一致）。

### 6.1 后端增量（新增 1 条公开只读路由，零新表）
- 新增 `GET /api/v1/cinema/tmdb/{type}/{tmdbId}`（`CinemaController` 公开只读路由由 14 条增至 15 条，同步更新 `CinemaControllerRoutesContractTest`）：
  - 参数校验：`type` 严格白名单 `{"movie", "tv"}`，`tmdbId` 必须为正整数（`<= 0` 返回 400 `INVALID_TMDB_ID`）；未配置 `MANGASHELF_TMDB_API_KEY` 返回 503 `TMDB_NOT_CONFIGURED`。
  - 单次请求 TMDB `/{type}/{tmdbId}?language=zh-CN&append_to_response=credits,recommendations`，经 30 分钟有界缓存（独立 `BoundedTtlCache<TmdbDetail>`）与既有 `tmdb` 断路器保护。
  - 返回 `TmdbDetail`：`tmdbId`、`type`、`title`、`originalTitle`、`tagline`、`overview`、`releaseDate`、`year`、`rate`、`voteCount`、`runtimeMinutes`、`seasonCount`、`episodeCount`、`status`、`countries`、`genres`、`directors`、`cast`（前 10 位）、`coverProxyUrl`、`backdropProxyUrl`、`recommendations`（最多 7 条规范化 `TmdbItem`）。

### 6.2 前端统一影片详情页（`web/src/pages/CinemaDetail.tsx`）
- 路由 `/cinema/detail`（懒加载拆包），统一识别三类查询参数：
  1. `provider=tmdb&type=movie|tv&id=<tmdbId>`
  2. `source=<sourceKey>&id=<vodId>`
  3. `provider=douban&type=movie|tv&id=<doubanId>&title=...&rate=...&cover=...`
- 视觉骨架 100% 复用 `CatalogDetail.tsx` 的 `.watch-page`、`.detail-crumb-row`、`.detail-anchor-bar`、`.detail-overview-grid`（312px `.detail-poster-card` + `.detail-identity` + `.detail-action-card` + `.detail-kpi-card` + `.detail-footprint-bar`）、`.detail-synopsis-grid`（8:4 简介与资料表）、`#episodes` 内嵌片源与分集网格、`#similar` 7 列相似推荐，在 `.is-cinema` 作用域下统一使用暖红强调色。
- 登录态下对当前激活片源的 `(sourceKey, vodId)` 接入既有影视收藏（`/api/v1/me/favorites/cinema/{sourceKey}/{vodId}` 及 `/status`）与服务端续播进度（`/api/v1/me/cinema-progress/item`），访客态零 `/api/v1/me/**` 请求。
- 删除不再使用的 `CinemaQuickPlayModal.tsx`，统一点击流：海报/标题/榜单行/详情入口 → `/cinema/detail?...`；播放入口对片源条目直达 `/cinema/play?...`、对 TMDB/豆瓣条目跳转 `/cinema/detail?...#episodes`；`/cinema/play` 顶部补充返回 `/cinema/detail` 入口。

### 6.3 2026-12-12 实现与验证补充

- 详情路径变量 `tmdbId` 使用局部绑定规则，非十进制或超出 long 范围的值统一由服务层按非法 ID 拒绝。详情上游 404 转为 `TMDB_NOT_FOUND`，在熔断阈值设为 1 的测试中仍保持 CLOSED。
- 选集链接传递从 0 开始的 `line` 与片源返回的 `ordinal`（`ep`）。显式线路优先于历史线路，详情与播放按相同时间规则选择本地或服务端进度。
- 收藏复用已实现的 `PUT /api/v1/me/favorites/cinema`、`DELETE /api/v1/me/favorites/cinema` 与 `PUT /api/v1/me/favorites/cinema/status`，用查询参数传递 `sourceKey` 与 `vodId`。仅登录后访问个人接口。
- 本轮后端测试 31 项通过，前端构建通过。离线验证边界见[验证记录](../../../docs/validation/redesign-cinema-discovery-and-index.md)第 6 节。实机验收仍在任务 5.4。

## 7. 2026-12-12 SSE 流式多源聚合搜索、单源缓存与并发提速

针对 36 路片源聚合慢（原先默认并发 8、同步死等 6 秒最慢长尾源、任一源失败即放弃整次缓存）的实测瓶颈，采用 **方案 B（SSE 流式推送 + 单源级缓存 + 并发 24 + 快源优先排序）**：

### 7.1 后端设计（新增 1 条公开只读 SSE 路由，零新表、零新依赖）
- **配置默认值升级（`MangaShelfProperties.Cinema`）**：
  - `maxConcurrency` 默认值由 `8` 提升至 `24`（上限仍为 `32`），充分释放 Java 25 虚拟线程并行度；
  - `sourceTimeoutMs` 默认 `3500`（原 `4000`），`searchTimeoutMs` 默认 `6000`。
- **单源级短期有界缓存（`CinemaCache`）**：
  - 新增 `BoundedTtlCache<SingleSourceCacheEntry> sourceSearch`（上限 `2048`，TTL `5 分钟`，由 `invalidateAllMacCms()` 一并清空并受 `generation` 保护）；
  - 任何单个片源搜索成功（`OK`）立即写入单源缓存；即使其余片源超时或失败，已成功片源的缓存依然生效，二次搜索或切入播放页时健康源毫秒级返回。
- **快源优先排序**：
  - 参与搜索的目标片源在提交虚拟线程前按「健康优先（`FAILED` 垫底）→ `priority` 升序 → `lastLatencyMs` 升序（null 视为较慢）」排序，优先把最快最稳的片源推入信号量。
- **SSE 流式端点 `GET /api/v1/cinema/search/stream`**（`CinemaController` 公开只读路由 15 → 16，同步更新 `CinemaControllerRoutesContractTest`）：
  - 与 `/search` 共用参数校验（`q` 非空且 ≤100 字符、`sources`、`includeAdult`）；
  - 响应 `text/event-stream;charset=UTF-8`，设置 `Cache-Control: no-cache` 与 `X-Accel-Buffering: no` 防止代理缓冲；
  - 事件协议：
    - `event: start`：`{"query","totalSources"}`
    - `event: source`：`{"status": SourceStatus, "items": List<SearchHit>, "sourcePriority": int}`（每个源完成立即经串行化发送器推送；命中单源缓存的源首批直推）
    - `event: done`：`{"query","totalSources","completedSources","totalHits"}`
  - 严格生命周期清理：`SseEmitter` 的 `onCompletion` / `onTimeout` / `onError` 及发送 `IOException` 均触发取消所有未完成 `Future`（`future.cancel(true)`），绝不残留僵尸虚拟线程；使用独立锁串行化 `emitter.send()` 与 `emitter.complete()`，彻底规避并发写 `SseEmitter` 异常。
- 原有 `GET /api/v1/cinema/search` 保持 100% 向后兼容，并同步受益于 24 并发、快源排序与单源级缓存。

### 7.2 前端流式接入（`web/src/lib/cinema.ts`、`CinemaDetail.tsx`、`Cinema.tsx`）
- 在 `web/src/lib/cinema.ts` 新增 `useCinemaSearchStream(query: string | null)` Hook：
  - 基于同源 `EventSource('/api/v1/cinema/search/stream?q=...')`，实时接收 `start` / `source` / `done` 事件；
  - 增量合并并按 `matchScore desc → hasM3u8 desc → sourcePriority asc → latencyMs asc` 排序，维护 `streaming`、`completedSources`、`totalSources`、`items`、`sourceStatuses`；
  - 组件卸载或关键词切换时立即 `eventSource.close()`，丢弃旧流事件；若 SSE 异常中断且尚未收到任何结果则显式报错支持重试（若已收到部分结果则优雅收敛展示已到达结果并允许重试）。
- **`CinemaDetail.tsx`**：
  - 接入 `useCinemaSearchStream`，**首个匹配片源到达（~100–300ms）即自动选中并加载选集**，无需等待其余慢源；
  - 后续更慢的片源静默追加到片源下拉选择器中；仅当用户尚未手动切换且当前未选中精确直连匹配（`matchScore === 3 && hasM3u8`）时，允许后续到达的更高匹配度片源自动升级，避免用户浏览选集时突然跳变；
  - 工具栏状态轻量化展示进度（流式期间显示 `匹配中 12/36…`，完成后显示 `共 N 个片源`）。
- **`Cinema.tsx`（`/cinema?q=...` 搜索结果页）**：
  - 接入 `useCinemaSearchStream`，首批命中即刻渲染海报网格，标题旁轻提示 `搜索中 12/36…`，彻底告别 6 秒白屏骨架。

### 7.3 2026-12-12 实现与验证补充

- 两个搜索端点共用单源缓存与调度逻辑。先按数据库可见范围和请求条件选源，再查单源缓存。缓存命中沿用原始耗时。代际检查与写入、全量失效共用同一把锁，防止检查和写入之间发生失效。
- 未命中的片源按健康态、优先级、已知延迟稳定排序，每个请求只向虚拟线程执行器提交并发上限内的任务。协调线程从完成队列取出结果后按序补位，避免慢源抢到先提交的快源名额。常规接口保持原状态顺序，SSE 按完成顺序发送。
- 原生 EventSource 会发送 `Accept: text/event-stream`。实测在建流前抛出业务异常时，Spring 默认无法协商出可写响应，已在统一业务异常处理器显式指定 JSON。
- 详情下拉列表按批次追加，每批内部优先最佳匹配。自动选择仅允许一次升级，直达、手动切源和手动切线均锁定当前片源。开发验证见[验证记录第 8 节](../../../docs/validation/redesign-cinema-discovery-and-index.md)。
