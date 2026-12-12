<div align="center">

![GemiNeko Showcase](docs/showcase.jpg)

# GemiNeko · 杰米猫

**番剧追更、影视聚合、跨源漫画与本地多语言语义检索平台**（仓库工程代号 `MangaShelf`）

[核心能力](#核心能力) · [系统架构](#系统架构与技术栈) · [实测基准](#核心实测基准) · [快速开始](#快速开始) · [项目进度](docs/PROGRESS.md) · [部署指南](docs/deploy-server.md)

</div>

---

GemiNeko 是一套面向番剧与漫画读者的全栈内容平台，采用明暗双主题液态玻璃界面，无广告。访客免登录即可浏览、播放与检索公开目录；登录后解锁收藏书架、跨端进度同步、站内追更通知中心与个人 `.ics` 追番日历，并可通过限权开放 API 与独立创作客户端 MangaWeaver 形成素材导出与成片发布闭环（见 [集成协议](docs/api/mangaweaver-integration.md)）。

> 完整的历史里程碑（M0 – M35、Backend V2、Wave 1 – 4、P0 / P1-1、影视专区 Phase 1–2）与后续演进规划已独立维护于 **[项目进度记录 · docs/PROGRESS.md](docs/PROGRESS.md)**。

---

## 核心能力

| 模块 | 能力亮点 |
| --- | --- |
| **番剧追更与时刻表** | 接入 Bangumi 季度元数据与多线路聚合目录，支持精确播映时段 / 季度 / 未看筛选、正片与 PV 分组、站内弹幕、多线路自动回退续播与个人 `.ics` 日历订阅。 |
| **影视空间与多源聚合** | 三通道互补发现（MacCMS 片源实时最新 + 豆瓣热榜 + 可选 TMDB 全球片库）与白名单海报代理；支持兼容 MoonTV `config.json` 的片源批量导入/测活、多源并发搜索与无感换源播放。可通过清单代理清洗 `.m3u8` 广告切片，登录后支持云端收藏和在 `/me` 影视空间续播。管理员可预检并导入远端片源订阅，支持 Base58 编码。 |
| **跨源漫画与沉浸阅读** | 聚合哔哩漫画、腾讯动漫与声明式 / 浏览器漫画源，支持同作跨源合并与漫番双向关联；阅读器提供 RTL、单双页、首页单排、点击分区、横滑翻页与按阅读位置按需懒加载。 |
| **WebGPU 4K 实时超清** | 播放器按需懒加载 `hls.js`，内置浏览器端 WebGPU / WebGL（`anime4k-webgpu`）实时超清滤镜；后端快解收敛 6 秒总预算并保留旧链续播能力。 |
| **本地多语言混合检索** | 零外部推理密钥，基于 PostgreSQL `pg_trgm` + `pgvector` 与本地 ONNX `multilingual-e5-small`（384 维），内置实时权限前置过滤、`VectorGate` 无答案门限与最多 8 项字面排除词。 |
| **追更通知与多端隔离** | 通用领域事件 Outbox 驱动持久化站内追更提醒，支持桌面液态玻璃铃铛、移动端角标、已读补拉与跨标签页账号切换会话隔离。 |
| **创作闭环与可观测运维** | 限权 API Token 支持素材导出与成片回传；内置 12 面板自动配置 Grafana 看板与 6 条低噪 Prometheus 告警规则，一键 Docker Compose 全栈启动。 |

---

## 系统架构与技术栈

![系统架构](docs/architecture.png)

> 可编辑架构源文件见 [docs/architecture.drawio](docs/architecture.drawio)，单机多实例与跨机高可用演进边界见 [docs/distributed-evolution.md](docs/distributed-evolution.md)。

### 架构原则

- **模块化单体 · 双运行角色**：单一 Java 工程（213 个生产类）划分为 11 个顶层业务模块与 `external` 五子包严格 DAG，经 ArchUnit `10/10` 零例外门禁约束；打包为同一可执行 Jar，按 `api`（HikariCP 16）/ `worker`（HikariCP 8，`WebApplicationType.NONE`）角色独立部署（[ADR-001](docs/adr/ADR-001-modular-monolith-and-ownership.md) · [ADR-002](docs/adr/ADR-002-role-pools-and-virtual-threads.md)）。
- **数据库即唯一事实**：任务状态（`jobs`）与领域事件（Outbox）均在 PostgreSQL 事务内落盘，RabbitMQ 仅作通知派发与跨实例 L1 缓存失效广播；Worker 凭 `lease_token` Fencing 防脑裂，毒消息自动隔离至 `content.dlq`。
- **媒体 100% 对象存储直连**：自托管漫画页图与动画 MP4 经短期预签名 URL 直连 SeaweedFS（S3），支持 `Range` 拖动与 `ETag / 304`，Java API 转发媒体字节恒为 `0 B`。

### 技术栈

| 层级 | 选型与版本 |
| --- | --- |
| **后端服务** | Java 25 · Spring Boot 4.1.2 · Spring Security + Spring Session JDBC · Spring JDBC（显式 SQL）· ArchUnit 10 条架构门禁 |
| **AI 与检索** | Spring AI 2.0.2 · 本地 ONNX `multilingual-e5-small`（384 维，MIT）· `pgvector` + `pg_trgm` + IDF 重排 |
| **数据与缓存** | PostgreSQL 18（Flyway `V1–V44`）· L1 `HotspotCache` 跨实例失效广播 · Redis 7（可选 256MB LRU，元数据缓存 / 限流 / 定时同步互斥锁） |
| **异步与存储** | RabbitMQ 4（任务三队列 + 领域事件 + 缓存失效广播）· SeaweedFS 3.96（S3 私有桶） |
| **媒体与解析** | 固定 Python 任务入口（`processing/`）+ FFmpeg + Playwright（浏览器源按需隔离） |
| **前端界面** | React 19.2 · TypeScript 5.9 · Vite 7.1 · `hls.js` 1.7（按需拆包）· `anime4k-webgpu` |
| **可观测与部署** | Docker Compose（支持 `multi` 双实例与 `obs` Prometheus / Grafana 自动配置） |

---

## 核心实测基准

所有数值均来自本机真实 PostgreSQL 18 / RabbitMQ 4 / SeaweedFS 3.96 环境测量，无 Mock 估算：

| 维度 | 实测结果 | 验证报告 |
| --- | --- | --- |
| **高并发读路径与热点缓存** | 24 VUs × 12s（7,512 部目录）：`414.25 → 1,405.48 (3.39×) → 1,912.09 RPS (4.62×)`；p95 `89.52 → 22.36 ms`；热点命中率 `99.98%` | [读路径与缓存实测](docs/validation/benchmark-db-and-hotspot-cache.md) |
| **S3 媒体直连与翻页缓存** | Java API 转发媒体字节 `0 B`；30 次翻页 API 请求 `30 → 2 (-93.3%)`、p95 `18.05 → 4.72 ms (-73.9%)`、回看下载 `-100%`；MP4 `Range 206` TTFB `0.76–1.05 ms` | [媒体交付审计](docs/validation/audit-and-measure-media-delivery.md) |
| **本地多语言混合检索** | 80 条盲测集 `Recall@10 = 0.9975 / MRR@10 = 1.0000 / nDCG@10 = 0.9962`（暖缓存 p95 `22.45 ms`）；26 条中文留出集有答案 `Recall@10 = 1.0000`，无答案误报 `0/4` | [多语言检索评测](docs/validation/upgrade-multilingual-embedding-and-rerank.md) |
| **可靠性、架构与可观测门禁** | Java 25 全量测试 `237/237` · ArchUnit `10/10` · `37+27` 路由契约 · OpenSpec 严格校验 `15/15` · `promtool` 8 组告警边界回归（连接池耗尽不阻塞抓取） | [影视专区 Phase 1](docs/validation/add-cinema-section-phase1.md) · [Phase 2 验收](docs/validation/add-cinema-section-phase2.md) · [可观测看板升级](docs/validation/upgrade-observability-dashboard-for-wave4.md) · [故障注入验证](docs/validation/harden-reliable-jobs-and-fault-injection.md) |

---

## 快速开始

### 1. 启动基础设施与服务（本地开发）

```bash
# 1) 初始化环境变量并启动 PostgreSQL 18 + RabbitMQ 4 + SeaweedFS
cp .env.example .env
docker compose up -d

# 2) 构建并启动后端 API（首次启动自动执行 Flyway V1–V44 迁移）
cd server && ./mvnw package
java -jar target/mangashelf-server-0.1.0-SNAPSHOT.jar

# 3) 另开终端启动 Worker 角色（处理解析、转码校验、检索索引与外源同步）
MANGASHELF_PYTHON=$PWD/../processing/.venv/bin/python \
MANGASHELF_PROCESSING_ROOT=$PWD/.. \
MANGASHELF_WORK_ROOT=$PWD/../data/jobs \
java -jar target/mangashelf-server-0.1.0-SNAPSHOT.jar --mangashelf.role=worker

# 4) 启动前端开发服务器（http://localhost:5173，同源代理 /api 与 /media）
cd ../web && npm install && npm run dev
```

<details>
<summary>展开查看：Java 25 安装、Python 处理环境、可观测看板与外部源代理说明</summary>

#### Java 25（macOS Homebrew）

```bash
brew install openjdk@25
export JAVA_HOME="/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home"
```

#### Python 固定任务环境（浏览器漫画源 / OCR / 媒体校验）

```bash
python3 -m venv processing/.venv
processing/.venv/bin/pip install -r processing/requirements.txt
processing/.venv/bin/python -m playwright install chromium
```

> 若本机运行 API 时需直接调用浏览器漫画源，也需传入与 Worker 相同的 `MANGASHELF_PYTHON`、`MANGASHELF_PROCESSING_ROOT` 和 `MANGASHELF_WORK_ROOT`。

#### 启动可选可观测栈（Prometheus + 自动配置 12 面板 Grafana）

```bash
docker compose --profile full --profile obs up -d prometheus grafana
```

#### 外部漫画源出口代理与缓存说明

- **哔哩漫画**：目录与阅读统一走 Java HTTP，默认直连；可通过 `MANGASHELF_BILIBILI_PROXY` 指定代理，页图缓存默认上限 `512 MiB`、闲置 7 天过期（验收边界见 [bilibili-http-reader.md](docs/validation/bilibili-http-reader.md)）。
- **拷贝漫画**：详情与章节目录走官方 v3 API（Java HTTP，默认直连，出口受限时显式设置 `MANGASHELF_COPYMANGA_PROXY`）；浏览器解析与受限章节登录态配置见 [copymanga-http-chapters.md](docs/validation/copymanga-http-chapters.md)。
- **全站外部漫画按需加载**：所有外源漫画与条漫统一按阅读位置懒加载、支持单页重试，各源清单边界见 [external-manga-lazy-loading.md](docs/validation/external-manga-lazy-loading.md)。
- 生产服务器全栈部署（域名 / TLS / 邮件验证码 / 管理员初始化 / 备份）见 [docs/deploy-server.md](docs/deploy-server.md)。

</details>

### 2. 一键验证与基准复现

```bash
cd server && ./mvnw -B test -Dtest='*Test'            # 快速非容器单测（含 ArchUnit 10/10 与 37+27 路由契约）
cd server && ./mvnw -B test                           # 全量测试（含真实 PG 18 / RMQ 4 故障注入、事件、通知与检索 IT）
python3 -m unittest discover -s processing/tests -v   # Python 固定任务协议与快解单测
npm --prefix web run build                            # 前端 TypeScript 校验与按需拆包构建
openspec validate --all --strict --no-interactive     # OpenSpec 全库严格规范校验
```

<details>
<summary>展开查看：冒烟测试与压测脚本</summary>

```bash
./scripts/smoke-m0.sh                                 # 上传 → 核验 → 幂等冒烟
./scripts/smoke-m1.sh                                 # 双用户 / 发布 / 阅读 / 进度 / 越权全链路
python3 scripts/bench/run_load_bench.py --base http://127.0.0.1:8080 --vus 24 --duration 12
k6 run -e BASE_URL=http://127.0.0.1:8080 scripts/bench/k6-workload.js
processing/.venv/bin/python scripts/bench/run_media_bench.py --mode prepare --fixture /tmp/fx.json
```

</details>

---

## 文档导航

| 文档 | 内容说明 |
| --- | --- |
| [docs/PROGRESS.md](docs/PROGRESS.md) | 完整里程碑交付历史（M0 – M35、Wave 1 – 4、P0 / P1-1、影视专区 Phase 1–2）与后续规划 |
| [docs/DESIGN.md](docs/DESIGN.md) | 唯一核心设计文档（产品边界、领域模型、异步协议、目录约定与安全红线） |
| [docs/architecture.png](docs/architecture.png) / [.drawio](docs/architecture.drawio) | Wave 4 对齐版系统架构图与可编辑 Draw.io 源文件 |
| [ADR-001](docs/adr/ADR-001-modular-monolith-and-ownership.md) · [ADR-002](docs/adr/ADR-002-role-pools-and-virtual-threads.md) | 模块化单体边界、数据所有权、分角色连接池与 Java 25 虚拟线程决策记录 |
| [docs/distributed-evolution.md](docs/distributed-evolution.md) | 单机多实例已验证边界与远期跨机 / 高可用演进路线 |
| [docs/deploy-server.md](docs/deploy-server.md) | Docker Compose 全栈部署、TLS、SMTP 邮箱验证、管理员初始化与备份恢复 |
| [docs/api/mangaweaver-integration.md](docs/api/mangaweaver-integration.md) | 面向 MangaWeaver 创作客户端的限权 Token 与素材/成片集成协议 |
| [docs/validation/](docs/validation/) | 各里程碑、性能基准、媒体审计、故障注入与架构治理实测报告集合 |
