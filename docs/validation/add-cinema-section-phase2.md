# 影视专区 Phase 2（`add-cinema-section-phase2`）实测与验证报告

- **验证日期**：2026-12-06
- **覆盖范围**：受控 `.m3u8` 广告切片清洗清单代理、服务端影视收藏与个人空间（`/me`）历史/续播整合（Flyway `V44`）、管理员远端订阅 / Base58 预检与导入，以及全量独立代码审计加固。
- **构建环境**：Java 25（Homebrew OpenJDK 25）、Spring Boot 4.1.2、PostgreSQL 18（`pgvector/pgvector:pg18` Testcontainers）、RabbitMQ 4（Testcontainers）、React 19.2 / Vite 7.3.7。

---

## 1. 自动化测试与门禁实测

| 验证项 | 命令 | 实测结果 |
| --- | --- | --- |
| **后端全量测试套件** | `JAVA_HOME=... ./server/mvnw -f server/pom.xml -B test` | ✅ **237/237** 通过，0 失败、0 跳过（`02:05 min`） |
| **ArchUnit 架构门禁** | `ArchitectureRulesTest`（含全量套件内） | ✅ **10/10** 零例外通过（`library` 与 `external` 零 Java 互引，`external` 五子包严格 DAG，无私自构造 `HttpClient`，Controller 零直连 `JdbcTemplate`） |
| **路由与鉴权契约** | `ExternalControllerRoutesContractTest` + `CinemaControllerRoutesContractTest` | ✅ 既有 **37** 条外部番剧/榜单路由 + 新增/扩展 **27** 条影视路由（14 公开 + 9 管理员 + 4 登录态进度）全锁定 |
| **Phase 2 纯逻辑单测** | `CinemaPhase2UnitTest` | ✅ **5/5** 通过（不连续广告段剔除 + RFC 8216 §5.2 AES-128 隐式 `IV=0x...` 自动补齐、SCTE-35 剔除、>40% 防误删回退、Master 子清单重写、HMAC-SHA256 验签/篡改/过期/深度越界、Base58 UTF-8 编解码/非法字符/超限预判） |
| **真实 PostgreSQL 18 集成测试** | `CinemaPhase2IT` + `CinemaSourcesIT` | ✅ **4/4** 场景通过（`V1–V44` 全量迁移、`favorites` 四选一 `CHECK` + `favorites_cinema_key` 部分唯一索引、`cinema_watch_progress` `CHECK`、收藏/状态切换、`expectedVersion` 乐观锁 `409 PROGRESS_CONFLICT`、`/me/history` & `/me/continue` 聚合、访客 `401` / 普通用户 `403` / 受限 Bearer API Token `403`、Base58 订阅 `dryRun` 预检与导入、私网 SSRF 拦截、HLS 篡改令牌 `403`） |
| **前端构建与类型校验** | `npm --prefix web run build` | ✅ `tsc -b && vite build` 通过（`3.78s`，0 错误） |
| **OpenSpec 严格规范校验** | `openspec validate --all --strict --no-interactive` | ✅ **16/16** 通过（15 主规范 + `add-cinema-section-phase2`） |

---

## 2. 独立代码审计与加固记录

完成初版实现后，通过独立只读评审子代理对全量 Phase 2 变更进行了安全、并发与协议审计，发现并全部修复以下关键问题：

1. **AES-128 隐式 IV 解密偏移修复（Critical）**：按 RFC 8216 §5.2，无显式 `IV=` 的 `#EXT-X-KEY:METHOD=AES-128` 依赖分片媒体序列号；删除中间广告段后，在 `HlsPlaylistCleaner` 中为后续序列号偏移的分片自动追加显式 `IV=0x%032x`（按原始 `origSeq`），并在跨越 `#EXT-X-DISCONTINUITY` 时重置 `emittedMap` 状态，已由单测断言验证。
2. **播放页 `?ep=` 锁死与登录闪断/进度竞态修复（Critical / Major）**：
   - 修复从 `/me?space=cinema` 带 `?ep=` 进入 `/cinema/play` 后手动切集被反向弹回的依赖数组缺陷；
   - 将登录态服务端进度写入收敛为单飞串行队列（`pendingSyncRef`），消除定时上报与切集/切线路/卸载 `force` 保存并发自造 `409`；
   - 等待 `authLoading` 稳定并仅依赖 `me?.id`，消除已登录用户刷新播放页的双次拉取闪断。
3. **Base58 防 CPU DoS 与订阅大小边界（Critical）**：在 `Base58Codec.decode` 进入大数转换前增加 `O(1)` 字节下界预判并缓存 `58^k` 幂次；Base58 解码上限收敛至 `512 KiB`，明文 `rawText` 上限保持 `2 MiB`。
4. **HLS 子清单成人源策略、防熔断投毒与 Bearer Token 隔离（Major）**：
   - `HlsTokenSigner` 载荷增加 `ia`（`includeAdult`）标记，`/hls/variant` 复核片源 `enabled` 与成人权限，且签发前校验子清单 URI 公网安全；
   - 上游非 `429` 的 `4xx` 清单/订阅响应改为非熔断 `ApiException`，防止公开端点被失效链接恶意打断路器；重定向解析 `IllegalArgumentException` 统一脱敏，不泄露 URL 查询参数；
   - `SecurityConfig` 将 `/api/v1/me/cinema-progress/**` 与 `/api/v1/me/favorites/**` 纳入交互式浏览器会话白名单，拦截外部受限 Bearer API Token 越权读写（已由 `CinemaPhase2IT` 实测返回 `403`）。

---

## 3. 已知限制与后续边界

- **零视频分片中转**：Java API 仅清洗 `.m3u8` 文本清单，`.ts`/`.m4s` 分片与加密密钥仍由浏览器直连片源 CDN；若个别片源 CDN 强制禁止跨域（CORS）或校验特定 `Referer`，播放页会在代理报错时自动回退一次直连并引导换源，但服务端不提供全量视频流中转。
- **多实例部署**：单实例无需配置 `MANGASHELF_CINEMA_HLS_SECRET`（进程内自动生成 256-bit 随机密钥）；多 API 实例部署时需在共享环境设置相同的 `MANGASHELF_CINEMA_HLS_SECRET` 以保证跨节点子清单 Token 验签一致。
- **远端订阅非定时拉取**：为防止第三方未知清单无人值守覆盖站点片源，远端订阅仅支持管理员在 `/settings` 手动触发预检与导入，不提供后台定时自动覆盖。
