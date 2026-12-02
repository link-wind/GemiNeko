## Why

当前前端构建产出中，首屏入口包达 542 kB 且 `Player` 静态打入约 600 kB 的 `hls.js`，导致 MP4 直链播放也额外下载 HLS 引擎；同时仓库缺少自动 CI 门禁、`openspec validate --all --strict` 残留 3 条既有格式警告，且 [DESIGN.md](../../../docs/DESIGN.md) 第 25 节与 [README.md](../../../README.md) 口径滞后于近一周已完成的演进。依据 DESIGN 第 20、21、23.3 节及 `AGENTS.md` 文档与验证纪律，先完成这轮基础工程收口，再进入下一阶段检索与功能演进。

## What Changes

- 将 `web/src/components/Player.tsx` 改为按需动态加载 `hls.js`（仅 HLS 流加载，直链 MP4 跳过下载），并在 `web/vite.config.ts` 增加 `manualChunks` 拆分首屏公共依赖与重型媒体引擎，压低首屏入口包与播放器组件体积。
- 补齐 GitHub Actions CI 工作流（`.github/workflows/ci.yml`），在推送与 PR 时自动校验后端单测、真实容器可靠性集成测试、Python 协议/解析单测、前端构建及 OpenSpec 严格校验。
- 修复 `external-animations` 与 `web-ui` 主规范的 3 条严格校验警告（补全 RFC 2119 关键字与 `Purpose` 说明），使全库规范通过 `openspec validate --all --strict`。
- 按「日期追加、不倒改历史段落」同步 `docs/DESIGN.md` 第 25 节与 `README.md` 的最新实施事实。

## Capabilities

### New Capabilities

### Modified Capabilities

- `web-ui`: 细化前端按需拆包要求，将 `hls.js` 纳入仅在 HLS 播放时动态加载的边界，并拆分首屏基础依赖包。
- `external-animations`: 补全既有「资源站目录同步」与「资源目录仅包含动漫分类」两条需求的 RFC 2119 规范用语（不改变现有业务语义）。

## Impact

- 影响范围：`web/src/components/Player.tsx`、`web/vite.config.ts`、`.github/workflows/ci.yml`、`openspec/specs/{external-animations,web-ui}/spec.md`、`docs/DESIGN.md`、`README.md` 及验证记录 `docs/validation/harden-ci-chunking-and-spec-hygiene.md`。
- 不改动数据库表结构、HTTP API 契约或生产数据；可随时独立回退。
