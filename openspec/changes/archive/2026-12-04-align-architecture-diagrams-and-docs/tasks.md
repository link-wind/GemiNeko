## 1. 架构图与导出同步

- [x] 1.1 更新 `docs/architecture.drawio` 对齐 Wave 4 后真实架构（11 顶层模块 DAG、`external` 四子包、基础设施护栏、PG 18 / RabbitMQ 4 / Redis 7 / SeaweedFS 与 API/Worker 双角色）
- [x] 1.2 使用本机 `drawio` CLI 导出 `docs/architecture.png` 并视觉检查清晰度与排版零重叠

## 2. 架构决策与演进文档现状对齐

- [x] 2.1 在 `docs/adr/ADR-001-modular-monolith-and-ownership.md` 末尾按日期追加 Wave 4-A / Wave 4-B 演进记录
- [x] 2.2 更新 `docs/distributed-evolution.md` 顶部状态并追加第 11 节（已落地能力、未实施边界与第 8 节现行代码路径对照）
- [x] 2.3 刷新 `README.md` 文档导航、技术形态表、Wave 1–4 里程碑与一键复现基线（218 项测试）

## 3. 核验、独立二审与归档

- [x] 3.1 校验新增/更新的所有相对链接存在，委派 Codex 执行独立只读事实二审并修复全部问题
- [x] 3.2 产出 `docs/validation/align-architecture-diagrams-and-docs.md`，跑通 `openspec validate --all --strict --no-interactive` 并归档提交
