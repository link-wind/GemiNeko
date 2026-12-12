# 变更提案：重构影视推荐页（/cinema）与新增统一索引影视分支（/index?kind=cinema）

## 为什么做（Why）

当前影视专区（`/cinema`）在 Phase 1/2 完成了三通道后端能力（MacCMS 实时源、豆瓣热榜、可选 TMDB 全球片库）、受控 `.m3u8` 去广告代理、服务端收藏与进度持久化，但前端仍把「浏览推荐」和「多维筛选检索」混在同一个工具型列表页中，且视觉缺乏电影级焦点表达：
1. `/cinema` 首屏缺少以电影画面为主角的沉浸式 Hero，也缺少「继续观看」与层次分明的推荐流，浏览氛围偏向普通筛选页；
2. 统一索引页 `/index` 仅支持「番剧 / 漫画」两个分支，与个人空间 `/me` 的「番剧 / 影视 / 漫画」三空间结构不对称；
3. TMDB 接口尚未透出宽屏剧照（`backdrop_path` / `w1280`），前端无法在 Hero 区域展示真正的宽屏电影剧照。

本变更结合设计评审结论（**「让电影画面负责制造氛围，让 GemiNeko 负责提供体验」**）：
- 将 `/cinema` 升级为克制、高品味的电影推荐首页（真实剧照 Hero + 真实历史驱动的继续观看 + 节奏清晰的推荐行 + 原地详情与快速选源层）；
- 在 `/index` 新增「影视」分支（`/index?kind=cinema`），承接多维筛选、排序、网格/列表双视图与翻页；
- 后端仅以最小增量支持 TMDB 宽屏剧照代理（`backdropProxyUrl` + `size=w500|w1280` 严格白名单），零新表、零新路由。

## 做什么（What Changes）

### 后端增量（零新表、零新路由）
- `TmdbCinemaClient`：解析 TMDB 返回项中的 `backdrop_path`，按白名单尺寸（`w500` / `w1280`）解析固定上游域名 `https://image.tmdb.org/t/p/{size}{path}`。
- `TmdbCinemaService`：`TmdbItem` 新增 `backdropProxyUrl` 字段；`fetchPoster(path, size)` 支持 `size` 参数（默认 `w500`，白名单仅允许 `w500` 与 `w1280`，非法值直接返回 400 `INVALID_IMAGE_SIZE`），并对不同尺寸隔离磁盘缓存键。
- `CinemaController`：`GET /api/v1/cinema/tmdb-poster` 新增可选查询参数 `size`（默认 `w500`），保持完全向后兼容。

### 前端重构与新增
- **视觉语义与频道色**：保留 GemiNeko 全站统一顶栏、品牌 Logo、间距体系与明暗双主题，仅新增克制的影视频道暖红强调色（`--cinema` 系列 Token），`SegmentedTabs` 扩展 `crimson` 频道色调（与番剧青 `cyan`、漫画粉 `rose` 并列）。
- **影视推荐页 `/cinema`**：
  - **电影剧照 Hero**：优先读取 TMDB 宽屏 `w1280` 剧照，无宽屏图或未启用 TMDB 时沿用 `Home.tsx` 同款「环境光背景 + 清晰竖海报」降级方案；文案克制，仅展示片名、年份/题材/评分、最多 2–3 行简介及主次两个操作，杜绝工程文案与冗余标签。
  - **继续观看**：仅在登录用户有服务端影视进度或访客有本地影视续播缓存时展示，提供宽卡、底部细红进度条、片名与进度信息，点击直达 `/cinema/play`。
  - **层次化推荐流**：包含本周热门（清晰比例的排名呈现，不重复叠加角标）、院线/近期剧集或高分精选、已启用片源刚上线（点击直达播放），并提供直达 `/index?kind=cinema` 的片库入口与搜索入口。
  - **原地详情与快速选源弹窗/抽屉**：点击 TMDB / 豆瓣作品时原地展示海报、简介并并发聚合片源，默认突出一条推荐线路直达播放，其余片源收纳在「切换线路」中；清晰呈现加载中、部分源超时、无匹配状态。
  - **向后兼容**：保留 `/cinema?q=...` 多源聚合搜索视图；若携带旧版筛选参数（如 `channel=tmdb&genre=...` 或 `channel=douban&tag=...`）可平滑衔接至对应索引筛选或保持可用。
- **统一索引页影视分支 `/index?kind=cinema`**：
  - 顶部分段切换扩展为「番剧 / 影视 / 漫画」，保持现有网格/列表视图切换与 URL 查询参数同步；
  - 根据当前数据源能力（TMDB / 豆瓣 / 片源最新）仅展示真实生效的筛选维度（类型、题材/标签、年份、排序、片源/分类），避免出现无效筛选控件；
  - 海报墙保持高密度低干扰，卡片点击分别直达播放（片源最新）或打开原地快速选源弹窗（TMDB / 豆瓣）。

## 影响范围（Impact）

- **参考设计**：`docs/DESIGN.md` 第 3.1/3.2 节（访客公开只读边界）、第 16.2 节（统一错误契约）、第 19 节（日志与凭据安全）、第 21 节（最小真实链路验证）。
- **影响规范**：
  - `specs/cinema/spec.md`（MODIFIED：TMDB 发现条目补充 `backdropProxyUrl` 与 `tmdb-poster` `size` 严格白名单）
  - `specs/web-ui/spec.md`（MODIFIED：统一索引新增影视分支；影视推荐页升级为电影主视觉推荐流 + 原地快速选源层）
- **核心代码范围**：
  - 后端：`server/src/main/java/com/mangashelf/external/cinema/{TmdbCinemaClient,TmdbCinemaService,CinemaController}.java` 及对应单测/路由测试
  - 前端：`web/src/api.ts`、`web/src/styles/{tokens,components,cinema,pages,responsive}.css`、`web/src/components/ui/SegmentedTabs.tsx`、`web/src/components/CinemaQuickPlayModal.tsx`（新组件）、`web/src/pages/Cinema.tsx`、`web/src/pages/CatalogIndex.tsx`、`web/src/pages/CinemaPlay.tsx`（若需复用的本地进度读取工具）
