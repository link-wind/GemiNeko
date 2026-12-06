# 影视专区 Phase 1（`add-cinema-section-phase1`）验证记录

- 日期：2026-12-06
- 变更：`openspec/changes/add-cinema-section-phase1/`
- 范围：三通道互补发现（MacCMS 片源实时最新 + 豆瓣热榜 + 可选 TMDB 片库）、严格白名单海报安全代理、兼容 MoonTV `config.json` 片源持久化管理与测活、多源并发聚合搜索与多线路直连播放、Web `/cinema` & `/cinema/play` 及 `/settings` 管理面板。

---

## 一、验证环境与命令

- **运行时**：Java `25.0.5`（Homebrew `openjdk@25`）、Spring Boot `4.1.2`、PostgreSQL 18（`pgvector/pgvector:pg18` 容器）、RabbitMQ 4（`rabbitmq:4-management` 容器）、Node / Vite `7.3.7` / TypeScript `5.9`、Python `3.14`。
- **执行命令**：
  1. `JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home ./server/mvnw -f server/pom.xml -B test`
  2. `python3 -m unittest discover -s processing/tests -v`
  3. `npm --prefix web run build`
  4. 豆瓣公开发现接口与海报防盗链真实网络联调（Python `urllib` 直连 `movie.douban.com` 与 `img*.doubanio.com`）
  5. `openspec validate --all --strict --no-interactive`

---

## 二、验证场景与实测结果

| 场景 | 验证方式与核心断言 | 实测结果 |
| --- | --- | --- |
| **Flyway `V43__cinema_sources.sql` 与数据库约束** | 在真实 PostgreSQL 18（`CinemaSourcesIT`）跑完 `V1–V43` 全量迁移；验证非法 `source_key`（大写/空格）、非 `http/https` 协议、非法 `last_status` 枚举、负延迟均被数据库 `CHECK` 约束拒绝 | ✅ 通过（迁移 43/43 耗时 `0.294s`，4 组约束全部精准触发 `DataIntegrityViolationException`） |
| **全链路鉴权与 CSRF / Token 边界** | 真实 `@ActiveProfiles("api")` Spring Security 链路（`CinemaSourcesIT`）：访客调公开能力/片源返 `200`；访客不带 CSRF 写 `/api/v1/admin/cinema/sources/**` 返 `401 UNAUTHENTICATED`；普通注册用户返 `403 FORBIDDEN`；管理员签发受限 `catalog:read` Bearer Token 调管理端 GET/POST 均返 `403 FORBIDDEN` | ✅ 通过 |
| **MoonTV `config.json` 导入/导出与 SSRF 拦截** | `CinemaSourcesIT` + `CinemaUnitTest`：批量导入合法公网源 + 成人源 + `127.0.0.1` + 非法 Key，精确返回 `imported=2, rejected=2`；重跑幂等 `skipped=2`；`replace` 全拦截或空 `api_site` 拒绝清空返 `400`；大写 `HTTPS://` 自动规范化小写入库；公开接口隐藏 `is_adult=true` 与 `enabled=false` 源；导出往返一致 | ✅ 通过 |
| **SSRF 防护（IPv4/IPv6/尾点/重定向/超限响应）** | `CinemaUnitTest`：拦截 `127.0.0.1`、`localhost`、`localhost.`、`foo.internal.`、`10.0.0.1`、`169.254.169.254`、`100.64.0.1`、`[fc00::1]`、`[::1]`、`[::127.0.0.1]`、`[64:ff9b::169.254.169.254]`、`[2002:7f00:0001::1]`、`user:pass@host`、`#fragment`、`file://`、`ftp://`；302 跳转至内网目标被逐跳拦截且目标命中 `0` 次；超 2 MiB 响应体被 `BoundedBodyHandler` 流式截断拒绝 | ✅ 通过 |
| **MacCMS V10 线路解析与多源并发超时聚合** | `CinemaUnitTest`：三段式 `标题$HTTPS://...m3u8$bfzy` 正确识别为 `hls`、名称含 `m3u8` 但仅网页链接的线路不被误判为 `m3u8`、`javascript:` 协议被丢弃；3 源并发搜索中 1 源挂起 3 秒在 `450ms` 总预算内经 `Future.cancel(true)` 真中断并标 `TIMEOUT`，健康源按相关性 + `hasM3u8` 正确排序；禁用源详情返回 `404` | ✅ 通过 |
| **豆瓣与可选 TMDB 发现、白名单海报代理与凭据脱敏** | `CinemaUnitTest` + 线上实测：豆瓣真实接口 `movie`（`可能的爱`）与 `tv`（`两京十五日`）均返 `200`，携带 `Referer: https://movie.douban.com/` 拉取海报返 `200 image/jpeg`（`19,137 B`）；非法豆瓣/TMDB 海报路径均返 `400`；未配 `MANGASHELF_TMDB_API_KEY` 返 `503 TMDB_NOT_CONFIGURED`；配 Key 后异常消息与熔断日志零泄露密钥；代理模式下跳过本地 fake-ip DNS 误杀 | ✅ 通过 |
| **架构与路由契约门禁** | `ArchitectureRulesTest` **10/10**（含规则 10 `external` 五子包严格 DAG：`cinema -> provider`，与 `anime`/`manga`/`discovery`/`seo` 零互引，统一 `ExternalHttpClients`）；`ExternalControllerRoutesContractTest`（既有 37 路由）+ `CinemaControllerRoutesContractTest`（12 公开 + 8 管理路由）全部通过 | ✅ 通过 |
| **全量后端 / Python / 前端构建 / OpenSpec** | Java 25 全量测试 **230/230**（0 失败，0 跳过，`01:41 min`）；Python 单测 **4/4**；前端 `tsc -b && vite build` 零错误（`Cinema` `6.14 kB` gzip、`CinemaPlay` `5.17 kB` gzip，`Player`/`hls.js` 保持懒加载拆包）；`openspec validate --all --strict` 全部通过 | ✅ 通过 |

---

## 三、独立只读评审与闭环修复摘要

完成首版实现后进行了全量只读代码评审，识别并修复以下全部关键问题且补充了对应回归测试：
1. **管理端鉴权与访客 401 契约**：`SecurityConfig` 与 `CinemaSourceController` 双层拦截受限 `TokenAuthentication`，并将未登录访客无 CSRF 写管理端请求统一映射为 `401 UNAUTHENTICATED`。
2. **`CinemaPlay` StrictMode 与播放状态竞态**：移除在 `<StrictMode>` 双挂载下锁死「多源切换」的 `siblingQueryRef`；切源时立刻清空旧 `detail` 防止遮罩下误播旧源；接入 `<Player onTimeTick>` 与激活快照键防止切集卸载覆盖新集进度；补齐 `Player.tsx` 非 HLS/MP4 失败二次兜底回调 `onFatal`。
3. **SSRF 与代理兼容**：`CinemaUriValidator` 收敛为单次 DNS 解析、剥离尾点、拒绝 `#fragment`、补全 IPv6 过渡/内嵌地址段并小写规范化协议头；豆瓣/TMDB 海报代理先走白名单语法校验（命中磁盘缓存零 DNS），直连回源才做本地 DNS 校验、显式代理模式交由代理出口避免 Clash fake-ip 误杀。
4. **并发预算、熔断与缓存一致性**：引入 `BoundedBodyHandler` 覆盖完整响应体读超时并将脏响应/超限包完整纳入 `ProviderResilienceGuard`；`CinemaAggregationService` 改用 `executor.submit` 支持真中断且仅在全部源成功时写入 5 分钟搜索缓存；`CinemaSourceService` 改用 `TransactionTemplate` 把 DNS 校验移出事务、事务提交后再递增 `CinemaCache` 代际号清缓存，并为 `checkAllEnabled` 增设总超时预算。
5. **`Cinema.tsx` 竞态与交互细节**：等待 `capabilities` 就绪再发首屏默认通道请求（避免白发豆瓣请求）；隔离 `sourcesReady` 防止直达搜索闪现空态；补全 `reqSeqRef` cleanup 防止迟到响应覆盖当前状态；优化 `CinemaSourceAdmin` 剪贴板回退与行级无闪烁更新。

---

## 四、已知边界（Phase 1 设计范围）

- 仓库不内置任何第三方灰色影视片源；管理员在 `/settings`「站点管理中心」粘贴 MoonTV `config.json` 后即刻生效。
- Phase 1 观看续播进度保存在浏览器本地 `localStorage`（有界 100 条 LRU），暂未接入服务端 `favorites` 表与个人空间历史（留待 Phase 2）。
- Phase 1 播放直连 `.m3u8` / `.mp4` 流，不做服务端 `.m3u8` 广告切片重写代理（留待 Phase 2）。
- TMDB 全球片库通道默认关闭，配置 `MANGASHELF_TMDB_API_KEY`（可选 `MANGASHELF_TMDB_PROXY`）后自动解锁。

---

## 五、浏览器端到端真机实测与现场修复（2026-12-06）

在本机真实运行环境（Java 25 API `localhost:8080` + PostgreSQL 18 `V43` + Vite `localhost:5173`）下，通过共享浏览器实测 `/cinema` 页面全流程：

- **现场发现并修复 3 项真实运行问题**：
  1. **Clash / Mihomo TUN fake-ip（`198.18.0.0/15`）误拦域名海报**：本机 TUN 模式将 `img3.doubanio.com` 解析为 `198.18.4.144`，触发了 `CinemaUriValidator` 对 `198.18.0.0/15` 的一刀切拦截。已优化为区分字面 IP 与域名解析——继续拦截字面 `http://198.18.0.1/...` 与所有私网/环回/CGNAT/云元数据/IPv6 过渡段，同时允许域名经本机 TUN fake-ip 正常解析；修复后重启 API，21 张豆瓣海报全部返回 `HTTP 200` + `ETag` + `Cache-Control: public, max-age=604800`。
  2. **`<button class="cinema-card">` 居中对齐偏差**：为 `.cinema-card` 补齐 `align-items: stretch; width: 100%`，并居中 `.cover-fallback` 首字占位，卡片标题与全站 `3:4` 栅格完全对齐。
  3. **零片源空态页容器宽度收缩**：为 `.cinema-page` / `.cinema-play-page` 补齐 `width: 100%`，切换至「片源最新」空态时顶栏玻璃卡片与分段条保持全宽 `1344px` 不收缩。
- **验证通过项**：
  - 访客免登录打开 `http://localhost:5173/cinema`：顶栏新增「影视」高亮，自动隐藏未配置的 TMDB 页签，豆瓣「电影」与「剧集 / 综艺」21 张高清海报全部经 `/api/v1/cinema/douban-poster` 加载（`status: 200`，零破图、零控制台异常）。
  - 切换「片源最新」空态提示友好且无布局塌陷；URL 查询参数与标签切换实时同步。
  - 修复后复跑 `ArchitectureRulesTest`（10/10）、`CinemaUnitTest`（6/6，新增 `198.18.0.1` 字面 IP 拦截断言）与 `npm --prefix web run build` 全部通过。
