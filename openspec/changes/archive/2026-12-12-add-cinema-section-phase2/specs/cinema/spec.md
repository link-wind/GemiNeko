## MODIFIED Requirements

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

## ADDED Requirements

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
