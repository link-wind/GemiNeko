# Proposal: Wave 4-C 架构图、ADR-001 与分布式演进文档对齐

## Why

自 2026-11-07 初始设计与 2026-11-12 分布式演进草案以来，后端已完成多轮实质性架构演进（含 Wave 1–4 全部工程与结构治理）：
- `docs/architecture.drawio` / `docs/architecture.png` 仍停留在 `2026-11-07` 初版（3 个抽象功能块，未体现 11 个顶层模块 DAG、`external` 四子包、`seo` 独立模块、`ExternalHttpClients` + `ProviderResilienceGuard`、Redis 可选缓存/三态互斥锁、RabbitMQ 任务三队列 + 领域事件拓扑与 L1 缓存广播、分角色 HikariCP 连接池）；
- `docs/adr/ADR-001-modular-monolith-and-ownership.md` 演进记录止步于 Wave 1-C（10 模块、7 条 ArchUnit），尚未补充 Wave 4-A/4-B 落地的 11 模块 DAG、`external` 四子包分层与 ArchUnit 10/10 门禁；
- `docs/distributed-evolution.md` 顶部仍标注「草案，未实现」，尚未按日期汇总截至 2026-12-03 已落地能力与仍未实施边界（跨机部署、基础设施高可用、K3s 等）；
- `README.md` 技术栈表仍含历史 `MinIO` 字样，一键复现测试数仍停留在 `125`（当前实测 `218`），且未索引 ADR 与 Wave 1–4 验证报告。

## What Changes

1. 刷新 `docs/architecture.drawio`，并使用本机 `drawio` CLI 同步导出 `docs/architecture.png`，如实呈现 Wave 4 之后的单工程 192 类双角色模块化单体、11 个顶层模块分层归属与核心单向依赖边界、`external/{provider,anime,manga,discovery}` 四子包完整 5 条依赖边 DAG、基础设施护栏、双角色共享组件及数据/消息/对象存储拓扑；
2. 在 `docs/adr/ADR-001-modular-monolith-and-ownership.md` 末尾按日期追加 Wave 4-A / Wave 4-B 演进记录（不倒改历史段落）；
3. 更新 `docs/distributed-evolution.md` 状态摘要并在末尾追加第 11 节《2026-12-03 现状对齐：已落地能力与未实施边界》（含 §8 历史路径迁移映射，不倒改历史章节）；
4. 刷新 `README.md` 文档索引、技术形态（`Spring Boot 4.1.2` / `SeaweedFS` / `Redis 7` / `ArchUnit 10/10`）、Wave 1–4 里程碑条目与实测复现数字（`218` 项后端测试）；
5. 产出 `docs/validation/align-architecture-diagrams-and-docs.md`，经 Codex 独立只读二审核验全部事实一致性与图片可读性后归档提交。

## Impact

- 仅涉及架构图与工程文档，不修改任何 Java / Python / TypeScript 生产代码、数据库迁移或运行时配置；
- 严格遵循 `AGENTS.md`：所有版本号与测试数字均来自真实构建与测量，历史章节不倒改，以日期追加演进事实，不写入未实现能力为「已实现」。
