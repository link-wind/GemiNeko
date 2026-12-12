# 实施任务清单：影视推荐页重构与统一索引影视分支

## 1. 后端增量（TMDB 宽屏剧照安全代理）
- [x] 1.1 更新 `TmdbCinemaClient`：解析 `backdrop_path` 存入 `RawTmdbItem`，支持按白名单尺寸（`w500` / `w1280`）解析固定上游域名图片 URI 并保持既有构造器兼容
- [x] 1.2 更新 `TmdbCinemaService` 与 `CinemaController`：`TmdbItem` 新增 `backdropProxyUrl`；`GET /api/v1/cinema/tmdb-poster` 新增可选 `size` 参数（默认 `w500`，仅允许 `w500` / `w1280`，非法值返回 400 `INVALID_IMAGE_SIZE`），按 `(size, path)` 隔离磁盘缓存
- [x] 1.3 补充后端单测与路由测试：覆盖 `backdropProxyUrl` 透出、`size=w1280` 正常代理、非法 `size`（如 `original`、`../w500`）返回 400、同路径不同尺寸缓存隔离，并确认 37 + 27 条路由契约与 ArchUnit 全通过

## 2. 前端基础视觉与共用组件
- [x] 2.1 在 `web/src/styles/tokens.css` 与 `web/src/styles/components.css` 新增克制的影视频道暖红 Token（明暗双主题适配），为 `SegmentedTabs` 扩展 `crimson` 色调
- [x] 2.2 更新 `web/src/api.ts`：`TmdbItem` 类型补充 `backdropProxyUrl: string`，抽取或补充本地访客影视进度读取工具函数
- [x] 2.3 新建 `web/src/components/CinemaQuickPlayModal.tsx`：承载 TMDB / 豆瓣作品的原地详情（真实海报/剧照、年份、评分、题材、简介）与实时多源并发选源（默认推荐线路 + 切换线路列表 + 搜索中/部分超时/无匹配/无片源状态 + `Esc` 关闭）

## 3. 前端页面重构与接入
- [x] 3.1 重构 `web/src/pages/Cinema.tsx` 与 `web/src/styles/cinema.css`：落地真实剧照 Hero（无宽屏图时沿用首页环境光+竖海报降级）、真实历史驱动的「继续观看」（无记录自动隐藏，访客零 `/api/v1/me/**` 请求）、克制的推荐流（本周热门、近期剧集/院线高分、片源刚上线）与完整影视索引入口，同时保留 `/cinema?q=...` 多源搜索视图并妥善兼容旧 `?channel=` 参数
- [x] 3.2 扩展 `web/src/pages/CatalogIndex.tsx` 及相关样式：新增 `kind=cinema`（「番剧 / 影视 / 漫画」三分支切换 + 统一网格/列表视图），按当前数据源（TMDB / 豆瓣 / 片源最新）仅渲染真实生效筛选维度，支持 URL 同步、分页与点击原地选源

## 4. 验证与归档
- [x] 4.1 执行后端测试套件（含影视单测、路由契约与 ArchUnit）与 `npm --prefix web run build`
- [x] 4.2 独立代码评审并修复发现的问题；重建本地 API 服务并用真实运行中的 TMDB / 豆瓣 / 36 路片源接口验证 `backdropProxyUrl`、`size=w1280` 200 返回与非法 `size` 400 拦截
- [x] 4.3 编写验证记录 `docs/validation/redesign-cinema-discovery-and-index.md` 并完成 OpenSpec 严格校验（`openspec validate --all --strict`）

## 5. 影片详情页（`/cinema/detail`）与全站统一跳转（方案 A）
- [x] 5.1 后端新增 `GET /api/v1/cinema/tmdb/{type}/{tmdbId}`（`TmdbCinemaClient`、`TmdbCinemaService`、`CinemaController`），解析 credits 与 recommendations 并加有界缓存与参数校验；更新 `CinemaControllerRoutesContractTest`（14 → 15）与 `CinemaUnitTest`
- [x] 5.2 前端新增 `web/src/pages/CinemaDetail.tsx` 并在 `web/src/App.tsx` 注册懒加载路由 `/cinema/detail` 与页面标题；更新 `web/src/api.ts` 与 `web/src/lib/cinema.ts`（`detailUrl` 与 `tmdbDetail`）
- [x] 5.3 移除 `CinemaQuickPlayModal.tsx`，统一更新 `CinemaDiscovery.tsx`、`Cinema.tsx`、`CinemaIndexPanel.tsx`、`CinemaPlay.tsx` 的跳转闭环与 `.is-cinema` 详情页暖红样式
- [x] 5.4 运行后端全量影视/路由/架构测试、前端构建、独立代码评审修复与实机 TMDB 详情接口验证

## 6. SSE 流式多源聚合与单源缓存提速（方案 B）
- [x] 6.1 升级 `MangaShelfProperties.Cinema`（默认并发 8 → 24，单源超时 3500ms）与 `CinemaCache`（新增单源级成功缓存 `sourceSearch` 随代际失效）
- [x] 6.2 更新 `CinemaAggregationService` 与 `CinemaController`：按健康态/优先级/历史延迟排序片源、复用单源级缓存、新增公开只读 SSE 端点 `GET /api/v1/cinema/search/stream`（带严格串行发送与断连取消清理）；更新 `CinemaControllerRoutesContractTest`（15 → 16）与 `CinemaUnitTest`
- [x] 6.3 前端新增 `useCinemaSearchStream` Hook 并接入 `CinemaDetail.tsx` 与 `Cinema.tsx` 搜索结果页（首批命中即出选集/卡片、后续静默追加不打断当前选集、切换/卸载立即关闭 SSE）
- [x] 6.4 后端测试、前端构建、独立代码评审修复与实机 SSE 首帧耗时联调验收
