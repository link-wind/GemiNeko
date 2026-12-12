## MODIFIED Requirements

### Requirement: 影视能力声明与三通道互补发现（片源最新 / 豆瓣 / 可选 TMDB）

系统 MUST 提供公开只读能力探测接口 `GET /api/v1/cinema/capabilities`，如实返回当前启用的非成人片源数量、`doubanEnabled` 与 `tmdbEnabled`（仅当服务端配置了有效 `MANGASHELF_TMDB_API_KEY` 时为 `true`），不得泄露任何接口密钥。系统 MUST 同时支持以下三个互补发现通道（访客免登录可访问）：
1. **片源实时最新通道**：允许针对任意已启用非成人片源拉取实时分类目录（`GET /api/v1/cinema/sources/{sourceKey}/categories`）与按分类/全量的最新更新分页（`GET /api/v1/cinema/sources/{sourceKey}/latest`），默认排除成人源、禁用或不存在的 `sourceKey` 返回 404，响应条目包含可直接进入播放页的 `sourceKey`、`vodId`、标题、封面、更新备注、年份、集数与 `hasM3u8` 标识，并对分类和最新列表执行有界短期缓存。
2. **豆瓣权威发现与安全海报代理**：从豆瓣公开发现接口拉取电影（`movie`）与剧集（`tv`）的分类标签与分页榜单条目，对上游响应做短期有界缓存与弹性熔断保护，上游不可用时显式返回 503；豆瓣海报代理端点（`GET /api/v1/cinema/douban-poster`）MUST 仅接受严格匹配 `https://img[1-9].doubanio.com/view/photo/...` 的 HTTPS 地址并通过公网地址防 SSRF 校验，经磁盘缓存与单飞合并返回 ETag / 304。
3. **可选 TMDB 全球片库发现、详情与安全海报/剧照代理**：当服务端配置 `MANGASHELF_TMDB_API_KEY` 时，提供电影与剧集的题材列表（`GET /api/v1/cinema/tmdb/genres`）、多维发现/榜单分页（`GET /api/v1/cinema/tmdb/discover`，支持 `feed=trending|now_playing|on_the_air|top_rated|discover`、题材 `genre`、年份 `year`、排序 `sort` 与分页）及单作品详情（`GET /api/v1/cinema/tmdb/{type}/{tmdbId}`，严格校验 `type` 仅允许 `movie|tv`、`tmdbId` 为正整数，返回规范化完整元数据含片名、原名、标语、简介、上映/首播日期、片长或季/集数、制片地区、状态、评分与评价人数、题材列表、导演、主演、`coverProxyUrl`、`backdropProxyUrl` 及相似推荐列表），返回发现条目 MUST 包含 `coverProxyUrl` 与 `backdropProxyUrl`（当 TMDB 返回有效 `backdrop_path` 时指向 `size=w1280` 的站内代理路径，缺失时为空字符串），上述接口均经短期有界缓存与独立断路器保护；提供固定上游域名 `https://image.tmdb.org/t/p/{size}` 的严格路径与尺寸白名单代理（`GET /api/v1/cinema/tmdb-poster`），`size` 参数可选且默认 `w500`，白名单 MUST 仅允许 `w500` 与 `w1280`（其他任意值直接返回 400），路径仅允许单段合法文件名并通过按 `(size, path)` 隔离的磁盘缓存返回 ETag / 304。当服务端未配置 TMDB Key 时，直接调用 TMDB 发现或详情接口 MUST 显式返回 503 `TMDB_NOT_CONFIGURED`，不得静默伪造数据。

#### Scenario: 访客浏览豆瓣热榜并经白名单代理加载海报

- **WHEN** 未登录访客请求 `GET /api/v1/cinema/douban/discover?type=movie&tag=热门&page=1&limit=20` 或 `type=tv`
- **THEN** 系统返回 200 与规范化条目列表（含 `doubanId`、`title`、`rate`、`coverProxyUrl`、`episodesInfo`、`isNew`），且 `coverProxyUrl` 指向站内豆瓣海报代理路径而非直接触发防盗链的原始外链

#### Scenario: 访客按片源实时分类浏览最新更新并直达播放

- **WHEN** 站点已配置启用片源，访客请求该片源的 `categories` 与 `latest?typeId=...&page=1`
- **THEN** 系统返回 200 与实时分类及最新更新分页条目（含 `vodId`、`remarks`、`hasM3u8`），禁用或不存在的片源返回 404，成人源默认拒绝返回

#### Scenario: 未配置 TMDB Key 时能力显式关闭且接口显式报错

- **WHEN** 服务端未设置 `MANGASHELF_TMDB_API_KEY`，客户端先后请求 `/api/v1/cinema/capabilities` 与 `/api/v1/cinema/tmdb/discover?type=movie`
- **THEN** 能力接口返回 `tmdbEnabled: false`；直接调用 TMDB 发现接口显式返回 503 `TMDB_NOT_CONFIGURED` 且日志与响应均不含任何凭据信息

#### Scenario: 配置 TMDB Key 后支持题材与年份多维发现及安全海报代理

- **WHEN** 服务端已配置 `MANGASHELF_TMDB_API_KEY`，访客请求 `/api/v1/cinema/tmdb/discover?type=tv&feed=discover&genre=18&year=2025&page=1` 并加载返回的 `coverProxyUrl` 与 `backdropProxyUrl`
- **THEN** 系统通过受保护的 TMDB 客户端返回规范化分页结果、`totalPages` 与 `backdropProxyUrl`，且海报代理端点仅接受形如 `/<id>.(jpg|jpeg|png|webp)` 的合法路径与 `w500`/`w1280` 白名单尺寸，对不同尺寸独立缓存并返回 200 与 `ETag`

#### Scenario: 非法或非白名单海报地址被拒绝

- **WHEN** 客户端向豆瓣海报代理或 TMDB 海报代理传入私网 IP、环回地址、非 HTTPS 地址、含 `..` 路径穿越、非白名单域名/路径，或向 TMDB 代理传入白名单之外的 `size`（如 `original`、`../w500`）
- **THEN** 系统 MUST 直接返回 400 错误且不发起任何上游 HTTP 请求

#### Scenario: 获取 TMDB 影片完整详情与相似推荐并拦截非法参数

- **WHEN** 服务端已配置 `MANGASHELF_TMDB_API_KEY`，访客请求 `GET /api/v1/cinema/tmdb/movie/12345`；以及传入非法 `type`（如 `anime`）或非正整数 `tmdbId`（如 `0`）
- **THEN** 合法请求返回 200 与完整详情（含导演、主演、片长/季集、地区、题材、`coverProxyUrl`、`backdropProxyUrl` 与相似推荐，且相似推荐海报均指向站内代理路径）；非法参数直接返回 400 且不发起任何上游请求；未配置 Key 时显式返回 503 `TMDB_NOT_CONFIGURED`

### Requirement: MacCMS V10 多源并发聚合搜索与线路详情解析

系统 MUST 提供公开只读的影视多源并发搜索（含常规聚合端点 `GET /api/v1/cinema/search` 与 SSE 流式推送端点 `GET /api/v1/cinema/search/stream`）及单源详情接口，访客免登录即可使用。搜索接口 MUST 仅查询已启用的片源，默认排除 `is_adult = true` 的成人源（仅在显式请求 `includeAdult=true` 时纳入），按片源健康态、优先级与历史实测延迟优先调度快源，在受控并发上限（默认 24，上限 32）、单源超时预算与全请求总时间预算内并发请求各片源，并按每个片源独立隔离断路器。系统 MUST 维护按 `(sourceKey, normalizedQuery)` 隔离的短期有界单源成功缓存（TTL 5 分钟，管理员变更片源后随代际号立即失效），确保个别片源偶发超时或故障时不作废其余健康片源的缓存结果。部分片源超时、报错或熔断时，系统 MUST 正常返回其余健康片源的聚合结果，同时在响应中附带每个参与片源的状态、耗时与命中数。聚合结果 MUST 按标题匹配相关性、是否包含直连 `m3u8` 线路、片源优先级与响应延迟综合排序。流式搜索端点（`GET /api/v1/cinema/search/stream`）MUST 返回 `text/event-stream`，依次推送 `start`、逐源即时到达的 `source` 事件与结束 `done` 事件；当客户端提前断开连接或总预算到期时 MUST 立即取消所有在途单源请求以防线程与连接泄漏。详情接口 MUST 仅允许查询数据库中已配置且已启用的片源（未知或已禁用片源返回 404），解析 `vod_play_from` 与 `vod_play_url` 为结构化线路与剧集列表，优先排列含直连 `m3u8` 的线路，并对每集明确标注播放类型（`hls` / `mp4` / `embed`）；服务端 MUST NOT 接受客户端传入任意 URL 进行探测或中转。

#### Scenario: 多源并发搜索在部分源故障时仍返回可用聚合结果

- **WHEN** 系统启用 3 个片源，其中 1 个超时或断路、2 个正常返回匹配影视条目，客户端发起 `GET /api/v1/cinema/search?q=测试电影`
- **THEN** 系统在总预算内返回 200，包含 2 个健康片源的聚合排序结果，且 `sourceStatuses` 如实标注 3 个片源各自的状态（`OK` / `TIMEOUT` / `CIRCUIT_OPEN` / `FAILED`）、实测耗时与命中数；2 个成功片源写入单源缓存，再次搜索同一关键词时这 2 个源直接命中缓存不重复回源

#### Scenario: 流式多源聚合按完成顺序实时推送并支持断连清理

- **WHEN** 系统启用多个快慢不同的片源，客户端发起 `GET /api/v1/cinema/search/stream?q=测试电影`
- **THEN** 系统返回 `text/event-stream` 并先推送 `start` 事件，快源完成后立即推送 `source` 事件而无需等待慢源，全部完成或达总预算后推送 `done` 事件并关闭流；若客户端提前关闭连接，服务端立即取消所有未完成的单源任务

#### Scenario: 默认搜索过滤成人片源且禁用源不可读取详情

- **WHEN** 数据库中存在一条 `is_adult = true` 的片源和一条 `enabled = false` 的片源
- **THEN** 默认 `GET /api/v1/cinema/search?q=...`、`GET /api/v1/cinema/search/stream?q=...` 与公开 `GET /api/v1/cinema/sources` 均不返回成人源与禁用源；直接请求禁用或不存在片源的详情端点返回 404

#### Scenario: 详情解析优先排序 m3u8 线路并拒绝非公开重定向

- **WHEN** 客户端请求已启用片源的影视详情，上游返回混合了普通网页嵌入线路与 `m3u8` 线路的数据
- **THEN** 系统解析并优先输出 `m3u8` 线路，每集明确标注 `hls` / `mp4` / `embed`；若任意上游响应尝试 301/302 重定向到私网或环回地址，系统 MUST 拦截并记为该源失败而不跟随请求
