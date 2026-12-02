## Context

动机见 `proposal.md`。本变更对应 [DESIGN.md](../../../docs/DESIGN.md) 第 20、21、23.3 与 25 节以及 `AGENTS.md` 的验证与文档纪律，不涉及数据库迁移或后端 API 契约变化。

当前现状：
- `npm --prefix web run build` 产出三个超 500 kB chunk：首屏入口 `index-*.js`（`542.30 kB`）、播放器 `Player-*.js`（`631.32 kB`，含静态引入的 `hls.js`）以及懒加载超清引擎 `index-*.js`（`3,450.67 kB`，`anime4k-webgpu`）。
- 仓库尚无 `.github/workflows` CI 门禁。
- `openspec validate --all --strict` 报告 `external-animations`（2 条需求缺少 `SHALL`/`MUST`）与 `web-ui`（`Purpose` 少于 50 字符）共 3 条既有格式警告。

## Goals / Non-Goals

**Goals:**
- 将首屏入口包与 `Player` 组件包压低至显著低于 500 kB，且直链 MP4 播放完全跳过下载 `hls.js`。
- 明确命名异步按需媒体引擎分包（`vendor-hls`、`vendor-anime4k`），不通过放宽阈值掩盖构建产物大小。
- 在 GitHub Actions 上建立轻快且可靠的自动化门禁（后端单测、真实容器可靠性 IT、Python 单测、前端构建、OpenSpec 严格校验）。
- 清零全库 OpenSpec 严格校验警告并同步 `DESIGN.md` 第 25 节与 `README.md` 口径。

**Non-Goals:**
- 不替换 `hls.js` 或 `anime4k-webgpu` 依赖本身，不修改超清管线与播放器交互逻辑。
- 不在 CI 中强制下载 127 MB Git LFS 模型来跑 `HybridSearchBenchmarkIT`（保留在本地/发布验收阶段运行，避免每次 PR 消耗 LFS 配额）。
- 不修改数据库 schema，不触发生产服务器远程操作。

## Decisions

### D1：`Player.tsx` 按需动态导入 `hls.js`
- 仅将 `hls.js` 作为 `import type` 引入，在 `kind === 'hls'` 分支中通过 `await import('hls.js')` 动态加载模块。
- 使用 `cancelled` 标志保护 `useEffect` 清理阶段：若在动态加载完成前用户切换集数、切换媒体源或卸载组件，则直接丢弃新创建的实例，防止竞态泄漏。
- 若浏览器不支持 MSE（`!Hls.isSupported()`，例如 Safari 原生 HLS），回退至现有原生 `<video>` 路径。
- 备选方案：仅在 `vite.config.ts` 拆 `vendor-hls` 而不改动态导入。缺点是播放直链 MP4（七色番高清线、站内动画）仍会预加载 600 kB 的 `hls.js`，因此改为动态导入。

### D2：`vite.config.ts` 分层 `manualChunks`
- 按变更频率与加载时机拆分第三方包：
  - `vendor-react`：`react`、`react-dom`、`react-router`、`react-router-dom`、`scheduler`
  - `vendor-motion`：`motion`、`framer-motion`
  - `vendor-ui`：`cmdk`、`sonner`（`embla-carousel` 保留在懒加载的 `CarouselRail` chunk，不挤占首屏）
  - `vendor-hls`：`hls.js`（懒加载）
  - `vendor-anime4k`：`anime4k-webgpu`（懒加载）
- 不上调 `chunkSizeWarningLimit` 来掩盖 `vendor-hls` / `vendor-anime4k` 的真实体积；在验证记录中明确标注两者为按需异步 chunk、首屏与非 HLS 播放均不加载。

### D3：GitHub Actions CI 拆分策略（`.github/workflows/ci.yml`）
- 触发条件：`push`（`main`）与 `pull_request`，启用 `concurrency` 自动取消同分支旧运行。
- 5 个并行独立 Job：
  1. `backend-unit`：Java 25（Temurin）+ Maven 缓存，执行 `./mvnw -B test -Dtest='*Test'`（快速验证全部非容器单测）。
  2. `backend-reliability-it`：Java 25（Temurin）+ Docker（ubuntu-latest 内置），执行 `./mvnw -B test -Dtest='OutboxReliabilityIT,WorkerLeaseFencingIT'`（真实 PostgreSQL 18 + RabbitMQ 4 故障注入回归，不依赖 Git LFS 模型）。
  3. `python-tests`：Python 3.12 标准库环境，执行 `python -m unittest discover -s processing/tests`（纯标准库单测，无需下载 Chromium）。
  4. `web-build`：Node 22 + npm 缓存，执行 `npm ci && npm run build`。
  5. `openspec-validate`：Node 22，执行 `npx --yes @fission-ai/openspec@1.9.0 validate --all --strict --no-interactive`。

### D4：主规范 `Purpose` 与文档口径同步
- OpenSpec delta 仅合并 `Requirements`，主规范 `Purpose` 需直接更新 `openspec/specs/external-animations/spec.md` 与 `openspec/specs/web-ui/spec.md`。
- `docs/DESIGN.md` 按 `AGENTS.md` 约定在 25 节末尾追加 `25.6`（2026-12-02），不倒改 25.2 等既有段落；`README.md` 补充 11-26 至 12-02 的里程碑与实测基线。

## Risks / Trade-offs

- [HLS 首帧轻微增加一次本地同源 chunk 拉取] → 仅首次播放 HLS 时触发且由浏览器缓存，直链 MP4 播放直接省去约 550–600 kB 下载，净收益明显。
- [CI 中 `backend-reliability-it` 依赖拉取 `pgvector/pgvector:pg18` 与 `rabbitmq:4-management` 镜像] → 仅 2 个官方常用镜像，ubuntu-latest 拉取通常在 30–60 秒内；配置了 `TESTCONTAINERS_RYUK_DISABLED=true`（由 `pom.xml` 既有配置保证）。
- [本地无 GitHub Actions 运行器无法直接执行工作流] → 本地验证 YAML 语法并逐条执行工作流内的等效命令（后端单测/全测、Python 单测、前端构建、`openspec validate --all --strict`），并将此限制记入验收文档。
