# cinema Specification

## Purpose

定义 GemiNeko（MangaShelf）影视专区（电影、电视剧、综艺与纪录片）Phase 1 后端能力契约：涵盖三通道互补发现（MacCMS 片源实时最新、豆瓣权威热榜、可选 TMDB 全球片库）与严格白名单海报安全代理、兼容 MoonTV `config.json` 的片源持久化管理与测活、多源并发聚合搜索与线路直链解析，以及全链路防 SSRF、熔断隔离与架构边界约束。

## Requirements

### Requirement: 影视能力声明与三通道互补发现（片源最新 / 豆瓣 / 可选 TMDB）

系统 MUST 提供公开只读能力探测接口 `GET /api/v1/cinema/capabilities`，如实返回当前启用的非成人片源数量、`doubanEnabled` 与 `tmdbEnabled`（仅当服务端配置了有效 `MANGASHELF_TMDB_API_KEY` 时为 `true`），不得泄露任何接口密钥。系统 MUST 同时支持以下三个互补发现通道（访客免登录可访问）：
1. **片源实时最新通道**：允许针对任意已启用非成人片源拉取实时分类目录（`GET /api/v1/cinema/sources/{sourceKey}/categories`）与按分类/全量的最新更新分页（`GET /api/v1/cinema/sources/{sourceKey}/latest`），默认排除成人源、禁用或不存在的 `sourceKey` 返回 404，响应条目包含可直接进入播放页的 `sourceKey`、`vodId`、标题、封面、更新备注、年份、集数与 `hasM3u8` 标识，并对分类和最新列表执行有界短期缓存。
2. **豆瓣权威发现与安全海报代理**：从豆瓣公开发现接口拉取电影（`movie`）与剧集（`tv`）的分类标签与分页榜单条目，对上游响应做短期有界缓存与弹性熔断保护，上游不可用时显式返回 503；豆瓣海报代理端点（`GET /api/v1/cinema/douban-poster`）MUST 仅接受严格匹配 `https://img[1-9].doubanio.com/view/photo/...` 的 HTTPS 地址并通过公网地址防 SSRF 校验，经磁盘缓存与单飞合并返回 ETag / 304。
3. **可选 TMDB 全球片库发现与安全海报代理**：当服务端配置 `MANGASHELF_TMDB_API_KEY` 时，提供电影与剧集的题材列表（`GET /api/v1/cinema/tmdb/genres`）及多维发现/榜单分页（`GET /api/v1/cinema/tmdb/discover`，支持 `feed=trending|now_playing|on_the_air|top_rated|discover`、题材 `genre`、年份 `year`、排序 `sort` 与分页），经短期有界缓存与独立断路器保护；提供固定上游域名 `https://image.tmdb.org/t/p/w500` 的严格路径白名单海报代理（`GET /api/v1/cinema/tmdb-poster`），仅允许单段合法文件名路径并通过磁盘缓存返回 ETag / 304。当服务端未配置 TMDB Key 时，直接调用 TMDB 发现接口 MUST 显式返回 503 `TMDB_NOT_CONFIGURED`，不得静默伪造数据。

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

- **WHEN** 服务端已配置 `MANGASHELF_TMDB_API_KEY`，访客请求 `/api/v1/cinema/tmdb/discover?type=tv&feed=discover&genre=18&year=2025&page=1` 并加载返回的 `coverProxyUrl`
- **THEN** 系统通过受保护的 TMDB 客户端返回规范化分页结果与 `totalPages`，且海报代理端点仅接受形如 `/<id>.(jpg|jpeg|png|webp)` 的合法路径，拦截路径穿越或任意 URL 并返回 400

#### Scenario: 非法或非白名单海报地址被拒绝

- **WHEN** 客户端向豆瓣海报代理或 TMDB 海报代理传入私网 IP、环回地址、非 HTTPS 地址、含 `..` 路径穿越或非白名单域名/路径
- **THEN** 系统 MUST 直接返回 400 错误且不发起任何上游 HTTP 请求

### Requirement: 兼容 MoonTV config.json 的影视片源管理与测活

系统 MUST 将影视 MacCMS V10 片源持久化在独立表中，包含唯一标识 `source_key`、显示名、API 地址、可选详情页地址、成人内容标记 `is_adult`、启停状态、优先级以及最近测活状态、延迟与错误摘要，并在数据库层强制关键约束（唯一键、状态枚举与合法 HTTP/HTTPS URL 前缀）。所有管理接口（列表、新增、编辑、删除、MoonTV JSON 批量导入/导出、单源与批量测活）MUST 仅允许管理员访问（未登录返回 401，普通登录用户返回 403）。批量导入 MUST 兼容标准 MoonTV `config.json` 的 `api_site` 对象结构，支持 `merge` 与 `replace` 模式，对每条片源 URL 执行公网地址防 SSRF 校验，返回逐条汇总结果（新增数、更新数、跳过数及被拒条目与明确原因），且任何导入或编辑变更后 MUST 立即失效相关聚合搜索、片源最新与详情缓存。

#### Scenario: 非管理员访问片源管理接口被拒绝

- **WHEN** 访客或普通登录用户调用 `/api/v1/admin/cinema/sources` 及其导入、导出或测活子路径
- **THEN** 访客收到 401 `UNAUTHENTICATED`，普通登录用户收到 403 `FORBIDDEN`，数据库状态不变

#### Scenario: 管理员粘贴 MoonTV config.json 批量导入并拦截 SSRF 地址

- **WHEN** 管理员提交包含 2 条合法公网 MacCMS V10 站点与 1 条指向 `http://127.0.0.1/api.php/provide/vod` 的 MoonTV `config.json`（`merge` 模式）
- **THEN** 系统成功入库 2 条合法片源并按 `source_key` 幂等更新，拦截私网地址条目并在响应的 `rejected` 列表中显式报告该 `key` 及拒绝原因

#### Scenario: 管理员执行片源测活并持久化结果

- **WHEN** 管理员调用单源测活或批量测活接口
- **THEN** 系统在超时预算内请求对应 MacCMS V10 列表接口（逐跳防 SSRF 校验重定向），校验响应 JSON 合法性并记录实测延迟与状态（`OK` 或 `FAILED` 及错误摘要）至数据库，返回最新片源状态

### Requirement: MacCMS V10 多源并发聚合搜索与线路详情解析

系统 MUST 提供公开只读的影视多源并发搜索与单源详情接口，访客免登录即可使用。搜索接口 MUST 仅查询已启用的片源，默认排除 `is_adult = true` 的成人源（仅在显式请求 `includeAdult=true` 时纳入），在受控并发上限、单源超时预算与全请求总时间预算内并发请求各片源，并按每个片源独立隔离断路器。部分片源超时、报错或熔断时，系统 MUST 正常返回其余健康片源的聚合结果，同时在响应中附带每个参与片源的状态、耗时与命中数。聚合结果 MUST 按标题匹配相关性、是否包含直连 `m3u8` 线路、片源优先级与响应延迟综合排序。详情接口 MUST 仅允许查询数据库中已配置且已启用的片源（未知或已禁用片源返回 404），解析 `vod_play_from` 与 `vod_play_url` 为结构化线路与剧集列表，优先排列含直连 `m3u8` 的线路，并对每集明确标注播放类型（`hls` / `mp4` / `embed`）；服务端 MUST NOT 接受客户端传入任意 URL 进行探测或中转。

#### Scenario: 多源并发搜索在部分源故障时仍返回可用聚合结果

- **WHEN** 系统启用 3 个片源，其中 1 个超时或断路、2 个正常返回匹配影视条目，客户端发起 `GET /api/v1/cinema/search?q=测试电影`
- **THEN** 系统在总预算内返回 200，包含 2 个健康片源的聚合排序结果，且 `sourceStatuses` 如实标注 3 个片源各自的状态（`OK` / `TIMEOUT` / `CIRCUIT_OPEN` / `FAILED`）、实测耗时与命中数

#### Scenario: 默认搜索过滤成人片源且禁用源不可读取详情

- **WHEN** 数据库中存在一条 `is_adult = true` 的片源和一条 `enabled = false` 的片源
- **THEN** 默认 `GET /api/v1/cinema/search?q=...` 与公开 `GET /api/v1/cinema/sources` 均不返回成人源与禁用源；直接请求禁用或不存在片源的详情端点返回 404

#### Scenario: 详情解析优先排序 m3u8 线路并拒绝非公开重定向

- **WHEN** 客户端请求已启用片源的影视详情，上游返回混合了普通网页嵌入线路与 `m3u8` 线路的数据
- **THEN** 系统解析并优先输出 `m3u8` 线路，每集明确标注 `hls` / `mp4` / `embed`；若任意上游响应尝试 301/302 重定向到私网或环回地址，系统 MUST 拦截并记为该源失败而不跟随请求

### Requirement: 影视模块架构边界与弹性可观测约束

影视模块 MUST 保持严格的模块化边界：全部对外 HTTP 请求 MUST 统一通过共享 HTTP 客户端工厂创建，所有对外调用 MUST 接入弹性熔断与指标埋点，并按 `douban`、`tmdb` 与 `cinema:<sourceKey>` 独立隔离断路桶；任何外部 API Key 与代理凭据 MUST NOT 写入日志或公开响应；影视模块 MUST 与番剧、漫画、发现及 SEO 模块保持零互相依赖，且 MUST NOT 修改已有外部番剧/榜单控制器的 37 条既有路由契约。

#### Scenario: 架构与路由契约门禁验证通过

- **WHEN** 执行后端自动化测试套件
- **THEN** 全仓架构门禁测试通过（影视子包仅单向依赖底层公共外部设施，与 `anime`/`manga`/`discovery`/`seo` 零循环、零互引，无私自构造 `HttpClient`，Controller 无 `JdbcTemplate` 依赖），且既有 37 条外部路由契约测试与新增影视路由契约测试全部通过
