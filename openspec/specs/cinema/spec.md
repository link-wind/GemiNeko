# cinema Specification

## Purpose

定义 GemiNeko（MangaShelf）影视专区（电影、电视剧、综艺与纪录片）Phase 1 后端能力契约：涵盖三通道互补发现（MacCMS 片源实时最新、豆瓣权威热榜、可选 TMDB 全球片库）与严格白名单海报安全代理、兼容 MoonTV `config.json` 的片源持久化管理与测活、多源并发聚合搜索与线路直链解析，以及全链路防 SSRF、熔断隔离与架构边界约束。

## Requirements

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

### Requirement: 兼容 MoonTV config.json 的影视片源管理与测活

系统 MUST 将影视 MacCMS V10 片源持久化在独立表中，包含唯一标识 `source_key`、显示名、API 地址、可选详情页地址、成人内容标记 `is_adult`、启停状态、优先级以及最近测活状态、延迟与错误摘要，并在数据库层强制关键约束（唯一键、状态枚举与合法 HTTP/HTTPS URL 前缀）。所有管理接口（列表、新增、编辑、删除、MoonTV JSON 批量导入/导出、远端订阅与 Base58 预检/导入、单源与批量测活）MUST 仅允许交互式管理员会话访问（未登录返回 401，普通登录用户与外部受限 Bearer API Token 返回 403）。批量导入 MUST 兼容标准 MoonTV `config.json` 的 `api_site` 对象结构，支持 `merge` 与 `replace` 模式，对每条片源 URL 执行公网地址防 SSRF 校验，返回逐条汇总结果（新增数、更新数、跳过数及被拒条目与明确原因），且任何导入或编辑变更后 MUST 立即失效相关聚合搜索、片源最新与详情缓存。远端订阅导入（`POST /api/v1/admin/cinema/sources/import-subscription`）MUST 支持两类输入（公网 HTTP/HTTPS 订阅地址或直接粘贴原始文本），自动识别明文 JSON 与标准 Base58 编码的 MoonTV 配置，强制防 SSRF 校验（逐跳最多 2 次公网重定向）、2 MiB 响应体上限、受控超时与独立断路器保护，并支持 `dryRun=true` 预检模式（返回预览明细而不写入数据库）；远端订阅凭据或查询参数 MUST NOT 写入日志。

#### Scenario: 非管理员访问片源管理接口被拒绝

- **WHEN** 访客、普通登录用户或持有受限 Bearer API Token 的客户端调用 `/api/v1/admin/cinema/sources` 及其导入、远端订阅、导出或测活子路径
- **THEN** 访客收到 401 `UNAUTHENTICATED`，普通登录用户与 Bearer Token 收到 403 `FORBIDDEN`，数据库状态不变且不发起任何外部订阅请求

#### Scenario: 管理员粘贴 MoonTV config.json 批量导入并拦截 SSRF 地址

- **WHEN** 管理员提交包含 2 条合法公网 MacCMS V10 站点与 1 条指向 `http://127.0.0.1/api.php/provide/vod` 的 MoonTV `config.json`（`merge` 模式）
- **THEN** 系统成功入库 2 条合法片源并按 `source_key` 幂等更新，拦截私网地址条目并在响应的 `rejected` 列表中显式报告该 `key` 及拒绝原因

#### Scenario: 管理员通过远端订阅或 Base58 预检并导入片源

- **WHEN** 管理员向 `/api/v1/admin/cinema/sources/import-subscription` 提交公网 Base58 编码订阅地址或 Base58 文本，先以 `dryRun=true` 预览、再以 `dryRun=false` 执行导入
- **THEN** `dryRun=true` 返回解码后的待新增/待更新/被拦截明细而不改动数据库；`dryRun=false` 在事务外完成逐条防 SSRF 校验并提交入库后失效影视缓存；若订阅地址指向私网或环回地址，直接返回 400 且不发起任何外部请求

#### Scenario: 管理员执行片源测活并持久化结果

- **WHEN** 管理员调用单源测活或批量测活接口
- **THEN** 系统在超时预算内请求对应 MacCMS V10 列表接口（逐跳防 SSRF 校验重定向），校验响应 JSON 合法性并记录实测延迟与状态（`OK` 或 `FAILED` 及错误摘要）至数据库，返回最新片源状态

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

### Requirement: 影视模块架构边界与弹性可观测约束

影视模块 MUST 保持严格的模块化边界：全部对外 HTTP 请求 MUST 统一通过共享 HTTP 客户端工厂创建，所有对外调用 MUST 接入弹性熔断与指标埋点，并按 `douban`、`tmdb` 与 `cinema:<sourceKey>` 独立隔离断路桶；任何外部 API Key 与代理凭据 MUST NOT 写入日志或公开响应；影视模块 MUST 与番剧、漫画、发现及 SEO 模块保持零互相依赖，且 MUST NOT 修改已有外部番剧/榜单控制器的 37 条既有路由契约。

#### Scenario: 架构与路由契约门禁验证通过

- **WHEN** 执行后端自动化测试套件
- **THEN** 全仓架构门禁测试通过（影视子包仅单向依赖底层公共外部设施，与 `anime`/`manga`/`discovery`/`seo` 零循环、零互引，无私自构造 `HttpClient`，Controller 无 `JdbcTemplate` 依赖），且既有 37 条外部路由契约测试与新增影视路由契约测试全部通过

### Requirement: 受控 .m3u8 广告切片清洗清单代理

系统 MUST 提供公开只读的受控 HLS（`.m3u8`）清单代理与广告切片清洗能力（访客免登录可使用）：
1. **严格目标绑定与零开放代理**：主清单端点（`GET /api/v1/cinema/hls/playlist`）MUST 仅接受已启用片源的 `(sourceKey, vodId, line, ep)` 参数（默认拒绝成人源，禁用或不存在片源/线路/剧集返回 404，非 `hls` 剧集返回 400），严禁接收客户端任意 URL。当上游返回多码率 Master Playlist（含 `#EXT-X-STREAM-INF`）时，系统 MUST 将子清单重写为站内受签名端点（`GET /api/v1/cinema/hls/variant?token=...`），签名 Token MUST 携带绑定子清单 URL、片源标识、清洗开关、嵌套深度（上限 2）与有限过期时间并经服务端 HMAC-SHA256 校验；篡改或过期 Token MUST 直接返回 403 且不发起上游请求。
2. **零视频分片中转与全链路防 SSRF**：服务端 MUST 仅拉取 `.m3u8` 文本清单（单次上限 2 MiB、逐跳防 SSRF 校验最多 2 跳、独立熔断隔离），将保留的媒体分片（`.ts`/`.m4s`/`.mp4` 等）及 `#EXT-X-KEY` / `#EXT-X-MAP` 的 `URI` 属性一律解析为绝对上游 URL，由浏览器直接向片源 CDN 拉取媒体分片，Java API 转发视频分片字节恒为 `0 B`。
3. **保守清洗与防误删护栏**：当 `adFilter=true`（默认）时，系统 MUST 清洗明确的广告区间（`#EXT-X-CUE-OUT`...`#EXT-X-CUE-IN` 及具备异域/异目录前缀短时或广告关键字特征的 `#EXT-X-DISCONTINUITY` 广告段），并正确保留后续正片所需的 `#EXT-X-KEY` / `#EXT-X-MAP` 上下文；若清洗将移除超过总时长 40% 或导致剩余分片数为 0，系统 MUST 自动中止清洗并回退输出完整绝对化原清单；当 `adFilter=false` 时仅做绝对 URL 重写不做广告剔除。响应 MUST 通过 `X-Cinema-Ad-Removed` 与 `X-Cinema-Ad-Duration-Sec` 头如实报告已剔除段数与时长。

#### Scenario: 清洗含不连续广告段的媒体清单并保留解密密钥与绝对分片地址

- **WHEN** 已启用片源某 HLS 剧集的上游 `.m3u8` 包含 1 段夹在 `#EXT-X-DISCONTINUITY` 之间的 15 秒异目录广告分片与正常正片分片（含相对路径 `#EXT-X-KEY` 与 `.ts`）
- **THEN** 请求 `GET /api/v1/cinema/hls/playlist?sourceKey=...&vodId=...&line=0&ep=0&adFilter=true` 返回 200 与 `application/vnd.apple.mpegurl`，广告分片被移除且响应头 `X-Cinema-Ad-Removed` ≥ 1，剩余正片分片与 `#EXT-X-KEY` 均为可直接访问的绝对 URL

#### Scenario: Master 多码率清单签发受限子清单 Token 并拦截篡改

- **WHEN** 上游主清单为包含 `#EXT-X-STREAM-INF` 的 Master Playlist，客户端获取主清单后依次使用有效 Token 与被篡改的 Token 请求 `/api/v1/cinema/hls/variant`
- **THEN** 主清单中的子清单路径被重写为站内 `/api/v1/cinema/hls/variant?token=...`；有效 Token 返回清洗后的子媒体清单，被篡改或过期的 Token 直接返回 403 且不发起上游 HTTP 请求

#### Scenario: 防误删护栏保护正常视频且拒绝私网重定向

- **WHEN** 某上游清单中待清洗候选段合计超过总时长 40%，或清单请求遭遇重定向至私网/环回地址
- **THEN** 触发防误删护栏时返回完整绝对化清单且 `X-Cinema-Ad-Removed: 0`；遭遇私网重定向时拦截并显式返回错误而不跟随请求

### Requirement: 服务端影视观看进度持久化与版本冲突保护

系统 MUST 为登录用户提供服务端影视观看进度持久化端点（`PUT /api/v1/me/cinema-progress`、`GET /api/v1/me/cinema-progress`、`GET /api/v1/me/cinema-progress/item`、`DELETE /api/v1/me/cinema-progress/item`），以 `(user_id, source_key, vod_id)` 作为主键记录最近观看的线路索引、集号、集名、播放位置、总时长、标题、安全封面地址及递增版本号。进度写入 MUST 携带 `expectedVersion`（首次写入为 0），版本匹配时更新并递增版本，不匹配时 MUST 返回 409 `PROGRESS_CONFLICT` 且 `details.current` 携带服务端当前快照，不得静默覆盖更新进度。未登录访客访问上述端点 MUST 返回 401 `UNAUTHENTICATED`。影视进度表 MUST 不对 `cinema_sources` 施加级联删除外键，确保管理员维护或替换片源时不丢失用户个人观看历史。

#### Scenario: 登录用户保存与恢复影视进度及版本冲突拦截

- **WHEN** 登录用户首次以 `expectedVersion=0` 保存某影视第 2 集 125 秒位置，随后另一旧设备以过期的 `expectedVersion=0` 尝试覆盖为第 1 集 10 秒
- **THEN** 首次写入成功并返回 `version=1` 快照；旧设备收到 409 `PROGRESS_CONFLICT` 且 `details.current` 包含第 2 集 125 秒的 `version=1` 快照，服务端位置不被回退覆盖

#### Scenario: 访客访问影视进度端点返回 401 且拒绝不安全封面 URL

- **WHEN** 未登录访客请求 `GET` 或 `PUT /api/v1/me/cinema-progress`，或登录用户提交含 `javascript:` 协议的 `coverUrl`
- **THEN** 访客收到 401 `UNAUTHENTICATED`；不安全封面地址被拒绝或拦截，返回 400 错误
