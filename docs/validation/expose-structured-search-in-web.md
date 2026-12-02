# 全站搜索页接入结构化高级检索验证记录

- 日期：2026-12-02
- 起始提交：`cae2733`
- 变更：`expose-structured-search-in-web`
- 环境：Apple Silicon macOS、OpenJDK 25.0.5、Docker Desktop 29.4.1（`pgvector/pgvector:pg18` + `rabbitmq:4-management`）、Node / Vite 7.3.7、OpenSpec CLI 1.9.0

## 1. 实现与契约核验

| 验证点 | 结果 | 说明 |
| --- | --- | --- |
| 番剧目录导航元数据富化 | ✅ 通过 | `HybridSearchBenchmarkIT#enrichesCatalogNavigationMetadataWithoutBreakingMissingRows` 实测返回 `/api/v1/bangumi-covers/990001?size=large`、`rating=8.7`、`remarks="全10集"` 与物化 `workId` |
| 漫画目录导航元数据富化 | ✅ 通过 | 同测试实测 `MANGA_CATALOG` 返回 `source="bilibili"`、`sourceItemId="mc-29001"`、`coverUrl` 与 `remarks`，供前端准确拼装 `/manga-ext/:id?source=...` |
| 底层目录缺失行宽容降级 | ✅ 通过 | 未写入目录表的合成文档仍正常召回，新增富化字段安全为 `null`，不丢弃结果、不抛错 |
| 实时权限、排除词与多语言检索回归 | ✅ 通过 | `HybridSearchBenchmarkIT` 全部 6 项在真实 PostgreSQL 18 上通过（含 80 条 test 盲测 + 26 条中文留出查询 + 下架/私有过滤 + `%`/`_` 字面排除） |
| 访客只读与同源 CSRF 边界 | ✅ 已核对 | `SecurityConfig` 已放行 `POST /api/v1/search/documents`；`CsrfCookieFilter` 在首次 GET 写入 `XSRF-TOKEN`，`web/src/api.ts` 自动附带 `X-XSRF-TOKEN` |
| 前端默认快搜与智能剧情切换 | ✅ 构建通过 | 默认无 `mode` / `exclude` 时零模型调用目录快搜；切换 `mode=smart` 或添加排除词（上限 8 项、单条 ≤60 字符）后调用 `POST /api/v1/search/documents` 并同步 URL |
| 模型未配置（503）显式降级 | ✅ 实现核验 | 捕获 `ApiError` `503 / SEMANTIC_UNAVAILABLE` 并展示错误提示横幅与「改用字面检索 / 切回目录快搜」按钮，不静默吞错 |

## 2. 自动化测试与构建结果

| 命令 | 结果 |
| --- | --- |
| `server/mvnw -f server/pom.xml -B test` | ✅ **125/125 通过**（0 失败，0 跳过，45.58 s，含 111 单测 + 8 可靠性 IT + 6 混合检索 IT） |
| `npm --prefix web run build` | ✅ 通过（1.98 s，`Search-*.js` 仅 `17.48 kB / gzip 6.18 kB`，首屏 `index` 保持 `48.63 kB`） |
| `openspec validate --all --strict --no-interactive` | ✅ 归档后 **13/13 通过**，0 警告 |

## 3. 已知限制

1. 本轮在真实 PostgreSQL/RabbitMQ 容器完成了后端富化、权限与检索回归，前端通过 TypeScript 严格类型检查与 Vite 生产构建；尚未使用真实在线实例数据做 Chromium 浏览器端视觉巡检（需待目标库执行 `POST /api/v1/admin/search-documents/sync?embed=true` 同步生产索引后实机点验）。
2. 当线上环境刚部署完新版本但尚未执行结构化文档向量同步时，智能剧情搜索返回空结果（前端空态已提示可切回目录快搜或放宽条件）。
