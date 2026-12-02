# CI 门禁、前端按需拆包与规范收口验证记录

- 日期：2026-12-02
- 起始提交：`1f325e8`
- 变更：`harden-ci-chunking-and-spec-hygiene`
- 环境：macOS（Apple Silicon）、OpenJDK 25.0.5、Docker Desktop 29.4.1、Node / Vite 7.3.7、Python 3.14、OpenSpec CLI 1.9.0

## 1. 前端分包与 HLS 按需懒加载对照

执行 `npm --prefix web run build`（`tsc -b && vite build`），实测产物对比如下：

| 产物分包 | 改造前（原始 / gzip） | 改造后（原始 / gzip） | 说明 |
| --- | ---: | ---: | --- |
| 首屏业务入口 `index-*.js` | `542.30 kB / 174.70 kB` | **`48.63 kB / 15.43 kB`** | 下降 `91.0%`，业务改动不再使基础依赖缓存整体失效 |
| `vendor-react-*.js` | 合并于 `index` | `261.76 kB / 83.24 kB` | React + ReactDOM + React Router 独立长期缓存 |
| `vendor-motion-*.js` | 合并于 `index` | `145.86 kB / 49.82 kB` | 动效库独立分包 |
| `vendor-ui-*.js` | 合并于 `index` | `85.19 kB / 26.71 kB` | `cmdk` + `sonner`（`embla-carousel` 留在按需 `CarouselRail` `20.87 kB`） |
| 播放器 `Player-*.js` | `631.32 kB / 198.02 kB` | **`35.46 kB / 12.33 kB`** | 下降 `94.4%`，静态 import 仅依赖 `index` 与 `vendor-react` |
| `vendor-hls-*.js`（按需） | 静态合入 `Player` | `596.60 kB / 186.18 kB` | 仅 `kind === 'hls'` 时动态 `import('hls.js')`，直链 MP4 跳过下载 |
| `vendor-anime4k-*.js`（按需） | `index-*.js` `3,450.67 kB / 946.56 kB` | `3,450.68 kB / 946.57 kB` | 命名显式化，仅用户开启浏览器端超清时按需下载 |

核对 `web/dist/index.html`：首屏仅加载 `index` 与 `vendor-react` / `vendor-ui` / `vendor-motion`，均不含 `vendor-hls` 与 `vendor-anime4k`。

## 2. CI 等效验证结果

| CI Job | 本地等效验证命令 | 结果 |
| --- | --- | --- |
| 工作流 YAML 校验 | `ruby -ryaml -e 'YAML.load_file(".github/workflows/ci.yml")'` | ✅ 合法，包含 5 个并行 Job |
| `backend-unit` | `server/mvnw -f server/pom.xml -B test -Dtest='*Test'`（Java 25） | ✅ **107/107 通过**（25 个单测类，10.81 s） |
| `backend-reliability-it` | `server/mvnw -f server/pom.xml -B test -Dtest='OutboxReliabilityIT,WorkerLeaseFencingIT'` | ✅ **8/8 通过**（真实 `pgvector/pgvector:pg18` + `rabbitmq:4-management`，13.87 s） |
| `python-tests` | `python3 -m unittest discover -s processing/tests -v` | ✅ **4/4 通过**（纯标准库，0.53 s） |
| `web-build` | `npm --prefix web run build` | ✅ 类型检查与生产构建通过（2.30 s） |
| `openspec-validate` | `openspec validate --all --strict --no-interactive` | ✅ 归档后 **13/13 规范全部通过**，0 警告 |

## 3. 文档口径与已知限制

- 已按「日期追加、不倒改历史段落」在 [DESIGN.md](../DESIGN.md) 第 25.6 节补充邮箱验证码注册、品牌与 SEO/GEO 预渲染、浏览器端实时超清与 CI 基线，并同步更新 [README.md](../../README.md)。
- **已知限制**：
  1. 本机无 GitHub Actions 托管运行器，`.github/workflows/ci.yml` 的实际远端触发需待推送至 GitHub 后观察首次运行。
  2. 为避免每次 PR 下载 127 MB Git LFS 模型，`HybridSearchBenchmarkIT` 未放入默认 CI，保留在本地及检索变更验收阶段执行。
  3. `vendor-hls`（`596.60 kB`）与 `vendor-anime4k`（`3,450.68 kB`）为第三方按需异步媒体引擎分包，本变更故意未调高 Vite 的 `chunkSizeWarningLimit` 来掩盖构建提示，仅确保首屏与非 HLS/非超清播放不加载上述分包。
  4. 本次变更未触碰生产服务器，V39–V40 的线上发布与数据库迁移仍留待生产发布窗口按 [deploy-server.md](../deploy-server.md) 执行。
