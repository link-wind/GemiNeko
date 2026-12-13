# 验证记录：影视推荐页重构与统一索引影视分支（redesign-cinema-discovery-and-index）

- **验证日期**：2026-12-12
- **对应 OpenSpec 变更（已归档）**：[2026-12-12-redesign-cinema-discovery-and-index](../../openspec/changes/archive/2026-12-12-redesign-cinema-discovery-and-index/proposal.md)
- **后端构建环境**：Java 25.0.5 + Spring Boot 4.1.2 + PostgreSQL 18（Docker / Testcontainers）+ 本地运行态 API（36 路启用 MacCMS 片源 + TMDB + 豆瓣）
- **前端构建环境**：Vite + TypeScript（`npm --prefix web run build`）

## 1. 自动化测试与构建结果

| 验证项 | 命令 / 范围 | 实测结果 |
|---|---|---|
| 后端单测、集成测试、路由契约与 ArchUnit | `./server/mvnw -f server/pom.xml test -Dtest="Cinema*,*Architecture*,*Route*"` | **29/29 通过**，0 失败、0 跳过（含 `CinemaUnitTest`、`CinemaPhase2UnitTest`、`CinemaPhase2IT`、`ArchitectureBoundaryTest`、`ExternalCatalogRouteContractTest`） |
| 前端生产构建（修复评审问题后复测） | `npm --prefix web run build` | **通过** |
| OpenSpec 全量严格校验 | `openspec validate --all --strict` | **全部通过** |
| Git 格式检查 | `git diff --check` | **通过** |

## 2. 真实运行态接口与海报/剧照代理验证

在热重启本地 `com.mangashelf.dev.api`（`http://127.0.0.1:8080`）与 Vite 开发服务（`http://127.0.0.1:5173`）后实测：

1. **能力接口**：`GET /api/v1/cinema/capabilities` → `200`，返回 `{"doubanEnabled":true,"tmdbEnabled":true,"enabledSourceCount":36,"defaultChannel":"latest"}`。
2. **TMDB 发现与宽屏剧照透出**：`GET /api/v1/cinema/tmdb/discover?type=movie&feed=trending&page=1` → `200`，返回 20 条真实电影条目，20/20 均带合法 `backdropProxyUrl`（含 `&size=w1280`）与 `coverProxyUrl`。
3. **TMDB `w1280` 宽屏剧照代理与条件缓存**：
   - `GET /api/v1/cinema/tmdb-poster?path=%2FvEfc6KRianTgAw66NXxNtHX0zap.jpg&size=w1280` → `200 image/webp`（68,130 B），返回 `ETag`；
   - 携带 `If-None-Match` 复请求 → `304 Not Modified`。
4. **同路径跨尺寸磁盘缓存隔离**：
   - 同一 `path` 请求 `size=w500` → `200`（15,838 B），`ETag` 与 `w1280` 完全不同，确认 `(size, path)` 磁盘缓存互不覆盖。
5. **非法 `size` 白名单拦截**：
   - 依次传入 `size=original`、`size=../w500`、`size=w780` → 全部直接返回 `400 INVALID_IMAGE_SIZE`，零上游请求。
6. **前端开发服务可达**：`GET http://127.0.0.1:5173/cinema` → `200`。

## 3. 独立只读代码评审与修复闭环

独立评审发现 **0 Critical / 2 Major / 3 Minor**，均已在本轮完成最小修复并复测构建通过：
- **Major-1（选源弹窗近似匹配保护）**：`CinemaQuickPlayModal.tsx` 不再硬丢弃 `matchScore === 0` 命中，无完全同名匹配时保留近似结果于展开列表，避免漏掉常见续集/副标题片源。
- **Major-2（豆瓣标签稳定顺序）**：`CinemaIndexPanel.tsx` 仅在当前 URL 标签不在上游列表中时补入，修复点击标签后胶囊跳位。
- **Minor-1（竖海报环境光模糊不漏边）**：`cinema.css` 将 `heroFade` 收敛至 `.cinema-still`，保留 `.hero-bg.is-ambient` 的 `scale(1.12)`。
- **Minor-2（空海报判空）**：`Cinema.tsx` 对环境光 `<img>` 增加 `poster(item)` 判空保护。
- **Minor-3（年份范围与窄屏下拉溢出保护）**：`CinemaIndexPanel.tsx` 对 URL `year` 裁剪至 `1900..2100`，`cinema.css` 为 `.cinema-select` 与 `.cinema-modal-head > div` 增加 `min-width: 0`。

## 4. 已知限制

- 豆瓣公开接口不返回简介，弹窗内仅在精确同名且年份不冲突的片源命中时通过详情补充简介；未命中时不伪造简介。
- 访客模式旧本地进度缓存缺少封面或总时长时仅保留续播入口，不虚构进度百分比。
- 尚未归档本 OpenSpec 变更与提交远端，待用户在真实浏览器体验 `/cinema` 与 `/index?kind=cinema` 确认最终视觉后再执行归档与提交。

## 5. 2026-12-12 布局统一修订复测

根据用户实机反馈完成全站布局统一与移除首页「继续观看」后复测：
- `/cinema` 统一使用 `.home-page.is-cinema`（`1680px`）、`.hero-slide` + `.hero-thumbs`、70/30 `.home-split-grid`（4×2 精选推荐 + 01–09 影视榜单侧栏）、`<CarouselRail>` 近期热映/口碑佳片、满宽 7 列最近更新网格与底部 `.home-explore-card` 热门题材探索；移除首页「继续观看」。
- `/index?kind=cinema` 取消 `1344px` 窄宽覆盖，与番剧/漫画索引统一 `1680px` 宽度、实心暖红激活胶囊、年份胶囊、底部内联搜索与重置、14 张骨架屏、统一 `.anime-poster-card` 网格及 `.index-list-card.card` 双栏横卡。
- 复测 `npm --prefix web run build`、`openspec validate --all --strict`（16/16）与 `git diff --check` 全部通过。

## 6. 2026-12-12 影片详情与统一跳转开发验证

- `./server/mvnw -f server/pom.xml test -Dtest="Cinema*,*Architecture*,*Route*"` 通过 31 项，失败、错误、跳过均为 0。公开影视路由增至 15 条。新增测试用本地 HTTP 测试服务验证电影与剧集字段、推荐图片白名单、按类型和 ID 缓存、404 不触发熔断，以及非法参数和缺少配置时零回源。集成测试的 Tomcat 在关闭时记录了 `AsynchronousCloseException`，测试正常结束。
- `npm --prefix web run build` 通过，生成独立的 `CinemaDetail` 分包。Vite 仍提示 HLS 和 Anime4K 依赖分包超过 500 kB。`git diff --check` 与本变更的 OpenSpec 严格校验通过。
- 临时 jsdom 测试使用模拟接口和播放器替身，验证 TMDB、豆瓣与片源入口、站内海报限制、无片源提示、近似结果、迟到响应隔离、30 集分段与倒序。选择第二条线路第 65 集时，播放器替身收到对应媒体地址，覆盖本地首条线路第 8 集记录。访客点击收藏和标记已看完时未访问个人接口，模拟登录后验证了进度、收藏、完成状态与切源隔离。
- 未重启运行中的服务，未连接真实 TMDB 详情接口，未验证浏览器视觉和真实媒体起播。独立评审与实机验收留在任务 5.4。

## 7. 2026-12-12 影片详情页独立代码评审修复与实机联调

- **实机联调（本地 `com.mangashelf.dev.api` 热重启后）**：
  - `GET /api/v1/cinema/tmdb/movie/1003596` → `200`（片名、165 分钟片长、评分与评价人数、导演/主演、制片地区与 7 部相似推荐全返回，海报均为站内代理路径）。
  - `GET /api/v1/cinema/tmdb/tv/256726` → `200`（1 季 22 集、连载中与 7 部相似推荐）。
  - 非法参数拦截：`type=anime` → `400 INVALID_TYPE`；`tmdbId=0` / `-5` → `400 INVALID_TMDB_ID`；不存在条目 `999999999` → `404 TMDB_NOT_FOUND`（不触发熔断）。
  - 前端路由 `http://127.0.0.1:5173/cinema/detail` → `200`。
- **独立只读代码评审（0 Critical / 2 Major / 4 Minor）修复**：
  - Major-1：`CinemaDetail.tsx` 对 `EpisodePicker` 的分段索引 `page` 增加 `Math.min(..., Math.max(0, chunks - 1))` 上界钳制，防止异步切线后分集网格空白。
  - Major-2：`CinemaPlay.tsx` 仅在 `byOrd >= 0` 时复用 `saved.positionMs`，防止切到较短线路时把旧集进度错套到第 1 集。
  - Minor-1/2/3：补齐 `CinemaDetail.tsx` 已看完图标按钮 `aria-label`、规范化大写 `source` 参数与 `CinemaController` `InitBinder` 空值保护。

## 8. 2026-12-12 SSE 搜索与单源缓存开发验证

- `./server/mvnw -f server/pom.xml test -Dtest="Cinema*,*Architecture*,*Route*"` 通过 36 项，失败、错误、跳过均为 0。公开影视路由 16 条，包含 `GET /api/v1/cinema/search/stream`。架构检查由仓库中的 `ArchitectureRulesTest` 执行。两个集成测试上下文关闭时仍出现 Tomcat 的 `AsynchronousCloseException`，未影响测试结果。
- 本地 HTTP 测试片源验证部分失败时的成功缓存复用、常规搜索与流式搜索共享缓存、改源失效。可控慢源与 MockMvc 验证调度顺序、慢源释放前已能读取快源事件、失效后在途任务无法回填、总预算到期时在途与排队源均报告超时，以及模拟 Servlet 断连回调后工作线程收到中断。
- 临时 PostgreSQL 与随机端口 Spring 实例通过真实访客 HTTP 请求验证 SSE 在命中缓存前过滤成人源和禁用源、显式选源与零源结束。缺少关键词并携带 `Accept: text/event-stream` 时返回 400 JSON。该测试使用预填单源缓存，没有访问公网片源。
- `npm --prefix web run build` 通过。Vite 仍提示 HLS 与 Anime4K 分包超过 500 kB。临时 jsdom 测试使用 EventSource 与详情接口替身，覆盖首批选集和搜索卡片出现、排序去重、仅升级一次、直达与手动选源保持、断流保留与重试、空态时机及换词和卸载清理。
- `openspec validate redesign-cinema-discovery-and-index --strict` 与 `git diff --check` 通过。未重启本地服务，未测真实 36 路片源的 SSE 首帧延迟和浏览器断连传播时间，独立评审与实机验收留在 6.4。

## 8. 2026-12-12 方案 B 实机 36 路源 SSE 压测与独立评审修复

- **实机 36 路片源 SSE 首帧耗时（本地 `com.mangashelf.dev.api` + Vite `:5173` 代理）**：
  - `:8080` 冷启动搜「流浪地球」：`start=57.4ms` → `first_source=355.5ms` → **首条命中 `697.4ms`** → `done=6109.8ms`（36/36 源、261 条命中）。
  - `:8080` 二次搜索「流浪地球」（单源级缓存命中）：`start=11.5ms` → **首条命中 `11.5ms`**（36/36 源、261 条命中），对比原 6 秒全量阻塞提速 ~500 倍。
  - `:5173` 经 Vite 代理冷启动搜「星际穿越」：`start=23.8ms` → `first_source=172.9ms` → **首条命中 `318.4ms`**（零代理缓冲，`X-Accel-Buffering: no`）→ `done=3902.3ms`（36/36 源、202 条命中）。
  - 非法 SSE 请求校验（`Accept: text/event-stream`）：空 `q` 返回 `400 application/json` (`EMPTY_QUERY`)，超长 `q` 返回 `400 application/json` (`QUERY_TOO_LONG`)。
- **独立只读代码评审（0 Critical / 2 Major / 4 Minor）修复**：
  - Major-1：`GlobalExceptionHandler` 为全部错误响应统一显式指定 `application/json`，新增 `MethodArgumentTypeMismatchException`（400）、`AsyncRequestNotUsableException`（静默）、`AsyncRequestTimeoutException`（已提交静默 / 未提交 503）与 `response.isCommitted()` 守卫；`CinemaAggregationService.Stream.send()` 在 `IOException` 后调用 `emitter.completeWithError(e)` 立即释放 `AsyncContext`。
  - Major-2：`CinemaAggregationService` 引入 `MIN_DISPATCH_BUDGET_MS = 100ms` 派发门槛并拦截 `CallerBudgetExceededException` 为 `TIMEOUT`，`MacCmsClient` 发包前余量 ≤20ms 改抛 `CallerBudgetExceededException`，避免剩余预算极小时误扣健康源断路器。
  - Minor-3/4/5/6：`CinemaDetail` 移除 `LoadDetail key` 中的 `me?.id`（消除登录水合中断重连 SSE），`useViewingState` 按账号作用域隔离乐观状态；无精确匹配且未选中片源时修正提示文案；`SearchBatch.collect()` 显式捕获 `CancellationException`；`Cinema.tsx` 统一用 `!search.interrupted` 守卫空态。

## 9. 2026-12-12 影视播放页布局统一与 SSE 流式多源切换

- [CinemaPlay.tsx](../../web/src/pages/CinemaPlay.tsx) 完全对齐番剧播放壳（`EpisodePlayerShell.tsx`）的 `.watch-page.watch-page-v2.is-cinema` 8:4 影院网格、双行标题头（`.watch-head-v2`）、紧贴播放器底部的 `.watch-dock` 一体化操控条（上/下集、刷新线路、HLS 去广告开关、宽屏、关灯、收藏、已看完、分享）、可展开 `.watch-synopsis-card`、右侧 `.watch-ep-dock`（20 集智能分段 + 4 列 `.watch-ep-tile` 含动态播放音柱 `.watch-eq-bars` + `.watch-line-footer`）与 `.watch-facts-card`。
- 播放页多源切换从原同步阻塞 `cinemaApi.search` 全面切换至 `useCinemaSearchStream`（SSE 流式 + 单源缓存），从详情页进入毫秒级秒出，冷搜首条百毫秒级到达并实时展示进度，同时完整保留切源续播、HLS 去广告自动回退直连与登录态云端进度冲突处理。
- 复测 `npm --prefix web run build`（`2.01s`）、`openspec validate --all --strict`（16/16）与 `git diff --check` 全部通过。

## 2026-12-13 影视横幅回归验证

- 生产旧版在 1450 × 920 的 Edge 视口下，1360 × 552 的横幅只显示 1256 × 46 的剧照。
- 通过 Node 22 生产构建后，用独立 Edge 会话加载修复版静态资源和真实站点接口。桌面画面层覆盖 1360 × 552，390 × 844 视口下画面层为 356 × 304，四张缩略图选中态与标题一致，文案和托盘不重叠。
- 拦截第一张剧照请求模拟失败，桌面、手机均显示完整海报。切换至下一项正常显示宽屏图。
- 本变更通过 OpenSpec 严格校验并归档。合并后的 web-ui 规范常规校验通过，严格校验仍提示两条既有需求描述超过 500 字。
