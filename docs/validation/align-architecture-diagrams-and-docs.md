# Wave 4-C 验证记录：系统架构图、ADR-001 与分布式演进文档现状对齐

- **验证日期**：2026-12-04
- **关联 OpenSpec**：`align-architecture-diagrams-and-docs`
- **基线提交**：Wave 4-A `6442f75` + Wave 4-B `2179ed6`（本波仅更新架构图与文档，不改动生产或测试代码）

---

## 1. 验证命令与结果汇总

| 检查项 | 命令 | 实测结果 |
| --- | --- | --- |
| 架构图导出与同步 | `/opt/homebrew/bin/drawio -x -f png -s 1.5 -b 24 --crop -o docs/architecture.png docs/architecture.drawio` | 导出成功，PNG 尺寸 `2600 × 2018`（`1.3 MB`），视觉检查无文字重叠、无裁切、边箭头清晰无遮挡 |
| XML 结构与引用完整性 | Python `xml.etree.ElementTree` 校验 `docs/architecture.drawio` | **61 个 `mxCell` ID 唯一**，全部 `parent`/`source`/`target` 引用有效 |
| Markdown 相对链接与空白检查 | 相对链接存在性脚本 + `git diff --check` | **0 断链、0 空白告警** |
| Codex 独立只读事实二审（2 轮） | 委派 Codex `gpt-6.2-astra` (`high`) 对照源码/配置/V1–V42 迁移逐项核验 | 第 1 轮（6 Major / 5 Minor / 1 Nit）与第 2 轮（1 Major / 3 Minor）**全部修复并复验** |
| OpenSpec 严格校验 | `openspec validate --all --strict --no-interactive` | **全部通过** |

---

## 2. 文档更新与事实核验摘要

1. **`docs/architecture.drawio` & `docs/architecture.png`**：
   - 如实呈现单工程 **192 个生产 Java 类**、**11 个顶层模块分层 DAG**、`external` 四子包完整 **5 条依赖边 DAG**（`discovery` 9 → `anime` 24 / `manga` 7 / `provider` 28、`anime` → `provider`、`manga` → `provider`；`anime` 与 `manga` 零互引、`seo` 3 与 `external` 零互引、`external.anime` 含 5 个 Controller）；
   - 明确区分双角色共享定时组件（`JobDispatcher`、`LeaseRecoveryScanner`）与 `@Profile("api")` / `@Profile("worker")` 专属组件，精确列出物理表名（`user_notifications`、`consumed_domain_events`、`search_documents`、`jobs`、`outbox_events`）及 RabbitMQ 4 交换机/持久队列/路由键/死信拓扑（`mangashelf.jobs`、`mangashelf.events`、`mangashelf.jobs.dlx` → `content.dlq`、`cache.invalidate` → 各 API 匿名队列）；
   - 如实标注当前两项边界例外：浏览器漫画源（如拷贝漫画搜索/受限章节）仍可由 API 进程拉起 Python/Playwright 子进程并绕过 Java 侧 `ExternalHttpClients`/`ProviderResilienceGuard`，且第三方受限站点登录态（Cookie / `storage_state`）暂通过任务参数传递（区别于严禁传入的 DB/S3 管理员/MangaShelf 站内会话凭据）。
2. **`docs/adr/ADR-001-modular-monolith-and-ownership.md`**：
   - 保留 2026-12-02 原始决策与 Wave 1-B/1-C 段落，按日期追加 Wave 4-A / Wave 4-B 演进记录，并将 `ExternalControllerRoutesContractTest` 覆盖范围精确限定至实际断言集合。
3. **`docs/distributed-evolution.md`**：
   - 保留第 1–10 节历史草案与 2026-11-12/13 注记，更新顶部状态并追加第 11 节，对照实测结果区分「已落地能力（含 `compose.yaml` + `deploy/compose.multi.yaml` + `--scale worker=2` 演练条件）」与「仍未实施边界（浏览器解析全面移入 Worker、第三方登录态收口、跨机部署、基础设施高可用、K3s 等）」，并补充第 8 节迁移后代码路径对照（含 `Shelf.tsx → Me.tsx`）。
4. **`README.md`**：
   - 补齐 `ADR-001` / `ADR-002` 与 `distributed-evolution.md` 索引，技术形态对齐 `Spring Boot 4.1.2` / `SeaweedFS 3.96` / `Redis 7` / `ArchUnit 10/10`，增补 Wave 1–4 里程碑与最新实测复现数字（218 项后端测试）。

---

## 3. 已知限制

- `docs/distributed-evolution.drawio` / `.png` 仍保留作为 2026-11-12 远期分布式目标草图（与第 1–9 节规划基线配套），未随本波覆盖；待第二阶段跨机部署或基础设施高可用真正落地后再单独更新。
