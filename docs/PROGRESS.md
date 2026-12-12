# GemiNeko（MangaShelf）项目进度与里程碑记录

本文集中维护项目自 M0 起的全量里程碑交付、架构治理波次与后续规划，保持根目录 [README.md](../README.md) 简洁聚焦。每个已完成项均对应 [docs/validation/](validation/) 下的真实构建与实测验证记录。

---

## 一、核心平台里程碑（M0 – M14：阅读、动画、检索与基础闭环）

| 阶段 | 范围 | 状态与验证记录 |
| --- | --- | --- |
| **M0 技术验证** | Java 25 / PG 18 / RabbitMQ 4 / SeaweedFS S3 签名 / Python 固定任务协议 | ✅ 2026-11-07 · [m0.md](validation/m0.md) |
| **M1 漫画阅读** | 身份会话、作品/章节/修订发布、图片/CBZ 解析、书架与进度 | ✅ 2026-11-08 · [m1.md](validation/m1.md) |
| **M2 动画观看** | 动画版本、漫画来源范围映射、媒体校验、播放器与原作跳转 | ✅ 2026-11-08 · [m2.md](validation/m2.md) |
| **M3 创作闭环** | 限权 API Token、素材导出、MangaWeaver 导入与成片主动发布 | ✅ 2026-11-08 · [m3.md](validation/m3.md) · [集成协议](api/mangaweaver-integration.md) |
| **M4 智能检索** | OCR、字面检索、Embedding、混合召回与引用式问答入口 | ✅ 2026-11-08 · [m4.md](validation/m4.md) |
| **M5 工程验收** | 中断恢复、越权边界、Docker 部署、备份恢复与容量实测 | ✅ 2026-11-08 · [m5.md](validation/m5.md) |
| **M6 外部动画** | 声明式规则源（Kazumi 兼容子集）、外部集搜索绑定与外链播放 | ✅ 2026-11-08 · [m6.md](validation/m6.md) |
| **M7 外部直链播放** | 无头嗅探解析直链、`hls.js` 站内播放、失效重解析续播 | ✅ 2026-11-08 · [m7.md](validation/m7.md) |
| **M8 资源目录** | 资源站全量/增量同步、目录浏览与点播物化入书库（7,506 部动漫） | ✅ 2026-11-08 · [m8.md](validation/m8.md) |
| **M9 Bangumi 元数据** | 本季新番日历、封面/评分、标题匹配与资源站反查、时刻表周视图、封面代理 | ✅ 2026-11-09 · [m9.md](validation/m9.md) |
| **M10 – M12 可用性闭环** | 搜索覆盖目录、周期同步、服务端进度/历史/续看、多线路与正片/PV 分组、暗色主题 | ✅ 2026-11-09 · [m10.md](validation/m10.md) |
| **M13 – M14 播放器与首页** | 自定义播放器皮肤、站内弹幕、首页轮播 Banner、高分榜与分类流 | ✅ 2026-11-09 · [m13.md](validation/m13.md) · [m14.md](validation/m14.md) |

---

## 二、多源漫画、阅读器与浏览态体验（M15 – M35）

| 阶段 | 范围 | 状态与验证记录 |
| --- | --- | --- |
| **M15 – M18 漫画专区与跨源** | `/manga` 索引与详情、多源注册表、哔哩漫画与跨源中文标题匹配、服务端漫画进度 | ✅ 2026-11-09 · [m15.md](validation/m15.md) · [m16.md](validation/m16.md) · [m17.md](validation/m17.md) · [m18.md](validation/m18.md) |
| **M19 – M20 浏览态播放** | 直达续播集、剧集直挂目录条目（普通播放免建作品）、加入书库整体收编 | ✅ 2026-11-09 · [m19.md](validation/m19.md) · [m20.md](validation/m20.md) |
| **M21 – M22 沉浸式阅读器** | 漫画 UI 改版、RTL 阅读方向、单双页/首页单排、点击分区、横滑与翻页动画 | ✅ 2026-11-09 · [m21.md](validation/m21.md) · [m22.md](validation/m22.md) |
| **M23 – M26 规则源与发现流** | 声明式漫画规则源（腾讯动漫等）、漫画发现流、中文多源综合热榜与同作跨源合并 | ✅ 2026-11-10 · [m23.md](validation/m23.md) · [m24.md](validation/m24.md) · [m25.md](validation/m25.md) · [m26.md](validation/m26.md) |
| **M29 – M35 浏览器源与性能优化** | 拷贝漫画、包子/嬉皮声明式浏览器源、按需懒加载阅读、哔哩 HTTP 站内阅读与页图缓存 | ✅ 2026-11-11 · [m29.md](validation/m29.md) · [m32.md](validation/m32.md) · [m33.md](validation/m33.md) · [m34.md](validation/m34.md) · [m35.md](validation/m35.md) · [bilibili-http-reader.md](validation/bilibili-http-reader.md) · [copymanga-http-chapters.md](validation/copymanga-http-chapters.md) |

---

## 三、工程可靠性、品牌改版与检索升级（2026-11-13 – 2026-12-02）

| 阶段 | 范围 | 状态与验证记录 |
| --- | --- | --- |
| **工程纪律与单机多实例** | 任务租约路由加固、Redis 共享缓存、单机双 API/双 Worker 演练、进度冲突统一、收藏/历史三分离、旧实现退役 | ✅ 2026-11-13 · [harden-job-lease-and-routing.md](validation/harden-job-lease-and-routing.md) · [redis-shared-cache-and-storage.md](validation/redis-shared-cache-and-storage.md) · [multi-instance-deployment.md](validation/multi-instance-deployment.md) · [separate-favorites-and-history.md](validation/separate-favorites-and-history.md) |
| **可靠性故障注入** | 数据库任务为事实、Outbox 互斥派发、Worker `lease_token` Fencing、`content.dlq` 毒消息隔离 | ✅ 2026-11-24 · [harden-reliable-jobs-and-fault-injection.md](validation/harden-reliable-jobs-and-fault-injection.md) |
| **性能与媒体交付实测** | V29 读路径索引 + `HotspotCache`（`414 → 1,912 RPS`）、SeaweedFS S3 100% 直连 + Range / 304、零 OCR 混合检索评测 | ✅ 2026-11-25 · [benchmark-db-and-hotspot-cache.md](validation/benchmark-db-and-hotspot-cache.md) · [audit-and-measure-media-delivery.md](validation/audit-and-measure-media-delivery.md) · [benchmark-and-optimize-hybrid-search.md](validation/benchmark-and-optimize-hybrid-search.md) |
| **液态玻璃改版与访客浏览** | GemiNeko 样式体系重塑、明暗双主题、公开内容访客可读/可播/可搜、私有操作原地引导登录 | ✅ 2026-11-25 · [polish-web-ui-liquid-glass.md](validation/polish-web-ui-liquid-glass.md) |
| **元数据深化、品牌与超清** | 精确时段/季度/未看筛选、高清横幅、个人 `.ics` 追番日历、GemiNeko 品牌与邮箱验证（V37）、七色番备用线、WebGPU/WebGL 实时超清、SEO / `llms.txt` / 预渲染 | ✅ 2026-11-26–12-01 · [enrich-metadata-status-detail-and-ics.md](validation/enrich-metadata-status-detail-and-ics.md) · [integrate-7sefun-backup-line.md](validation/integrate-7sefun-backup-line.md) |
| **Backend V2、跨目录关联与多语言语义检索** | 实时权限过滤、6s 快解总预算、结构化失败原因、物化保旧链续播（V39）、漫番双向关联（V40）、CI 门禁与按需拆包、`multilingual-e5-small` 384d + `VectorGate` 无答案门限 + IDF 重排、前端高级剧情搜索 | ✅ 2026-12-02 · [backend-v2.md](validation/backend-v2.md) · [link-manga-anime-catalog.md](validation/link-manga-anime-catalog.md) · [harden-ci-chunking-and-spec-hygiene.md](validation/harden-ci-chunking-and-spec-hygiene.md) · [upgrade-multilingual-embedding-and-rerank.md](validation/upgrade-multilingual-embedding-and-rerank.md) · [expose-structured-search-in-web.md](validation/expose-structured-search-in-web.md) |

---

## 四、后端架构治理、追更通知、可观测性与影视专区（2026-12-02 – 2026-12-12）

| 波次 | 范围 | 状态与验证记录 |
| --- | --- | --- |
| **Wave 0 – 1（模块边界与解环）** | 后端现状审计、Controller 裸 `JdbcTemplate` 清零、跨模块 `Repository` 清零、模块严格 DAG 与 ArchUnit 零例外门禁 | ✅ 2026-12-02 · [BACKEND_AUDIT.md](BACKEND_AUDIT.md) · [ADR-001](adr/ADR-001-modular-monolith-and-ownership.md) · [eliminate-remaining-cycles-and-cross-module-repos.md](validation/eliminate-remaining-cycles-and-cross-module-repos.md) |
| **Wave 2（事件总线、韧性与缓存广播）** | 通用领域事件 Outbox（V41）+ 检索文档增量同步、`ProviderResilienceGuard` 与 W3C Trace Context、L1 热点缓存 RabbitMQ 跨实例失效广播与播放快解总预算 | ✅ 2026-12-03 · [domain-event-outbox-and-incremental-search-sync.md](validation/domain-event-outbox-and-incremental-search-sync.md) · [provider-resilience-guard-and-trace-context.md](validation/provider-resilience-guard-and-trace-context.md) · [harden-cache-consistency-and-fast-resolve.md](validation/harden-cache-consistency-and-fast-resolve.md) |
| **Wave 3（运行态隔离与追更通知后端）** | 分角色 HikariCP 预算（`api=16` / `worker=8`）、Redis 定时同步三态互斥锁、Java 25 虚拟线程对照实验、持久化站内追更通知（V42）与权限隔离 | ✅ 2026-12-03 · [ADR-002](adr/ADR-002-role-pools-and-virtual-threads.md) · [configure-role-pools-and-workload-experiments.md](validation/configure-role-pools-and-workload-experiments.md) · [event-driven-catchup-notifications.md](validation/event-driven-catchup-notifications.md) |
| **Wave 4（HTTP 收口、模块拆解与文档对齐）** | 统一 `ExternalHttpClients` 工厂、全 Java HTTP 外源 `live`/`sync:*` 隔离熔断、独立 `seo` 模块、`external` 四子包严格 DAG、37 端点拆分与 ArchUnit 10/10、系统架构图与演进文档刷新 | ✅ 2026-12-03–04 · [unify-external-http-clients-and-resilience.md](validation/unify-external-http-clients-and-resilience.md) · [decompose-external-modules-and-seo.md](validation/decompose-external-modules-and-seo.md) · [align-architecture-diagrams-and-docs.md](validation/align-architecture-diagrams-and-docs.md) |
| **P0：Web 站内追更通知中心** | 桌面液态玻璃铃铛浮层、移动端角标、个人空间通知中心（全部/仅未读、自动补拉、失权 404 清理）与跨标签页账号切换会话隔离 | ✅ 2026-12-04 · [expose-catchup-notifications-in-web.md](validation/expose-catchup-notifications-in-web.md) |
| **P1-1：可观测看板与告警升级** | 5 组有界直方图分桶、`ExternalHttpClients` 活跃指标、`JobMetrics` 异步快照防连接池耗尽阻塞抓取、12 面板 Grafana 自动配置与 6 条低噪 Prometheus 告警 | ✅ 2026-12-06 · [upgrade-observability-dashboard-for-wave4.md](validation/upgrade-observability-dashboard-for-wave4.md) |
| **影视专区 Phase 1（电影 / 剧集）** | 三通道互补发现（MacCMS 片源最新 + 豆瓣热榜 + 可选 TMDB 片库）、白名单海报代理、兼容 MoonTV `config.json` 批量导入/导出与测活（V43）、多源并发搜索与复用播放器（`/cinema`、`/cinema/play`） | ✅ 2026-12-06 · [add-cinema-section-phase1.md](validation/add-cinema-section-phase1.md) |
| **影视专区 Phase 2（去广告代理 / 云端收藏与历史 / 远端订阅）** | 清单代理识别并剔除 `.m3u8` 广告切片，云端保存收藏与观看进度并在 `/me` 展示历史和续播入口，管理员可预检并导入远端订阅（支持 Base58） | ✅ 2026-12-06 · [add-cinema-section-phase2.md](validation/add-cinema-section-phase2.md) |
| **影视专区推荐页、统一索引、影片详情页与 SSE 流式聚合** | TMDB 宽屏剧照（`w1280`）与单作品详情接口（导演/主演/片长/相似推荐）、SSE 流式多源聚合（`/api/v1/cinema/search/stream`）+ 24 并发 + 5 分钟单源缓存（冷搜首条命中 `318–697ms`、二次命中 `11.5ms`）；全站统一骨架落地 `/cinema`、`/index?kind=cinema`、`/cinema/detail` 与 8:4 影院播放页 `/cinema/play` | ✅ 2026-12-12 · [redesign-cinema-discovery-and-index.md](validation/redesign-cinema-discovery-and-index.md) |
| **影视与动漫客户端 HLS `pLoader` 去广告** | 浏览器端 `hls.js` 自定义 `pLoader` 就地清洗 `.m3u8` 广告切片（含 AES-128 隐式 IV 保护与 40% 防误删护栏），影视实现 `client → proxy → direct` 三级自动兜底，动漫 HLS 线路同步支持去广告开关、异常回退原流与实时跳过秒数展示；后端代理超时下限解耦至 `6000–8000ms` | ✅ 2026-12-13 · [add-client-hls-ad-filter.md](validation/add-client-hls-ad-filter.md) |

---

## 五、后续规划（计划中，尚未实施）

- **浏览器漫画源运行态边界收口**：为 Playwright 浏览器漫画源补齐独立熔断/并发限制与 API 节点开关隔离，收口第三方站点登录态传递差异（见 [distributed-evolution.md](distributed-evolution.md) 第 11.2 节）。
- **远期跨机与高可用演进**：两机/三机真实跨机部署、PostgreSQL/Redis/RabbitMQ 高可用、外部页图迁入共享 S3 与前端 SSE 推送（按需推进）。
