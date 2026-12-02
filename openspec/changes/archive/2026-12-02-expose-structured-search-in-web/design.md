## Context

动机见 `proposal.md`。本变更对应 [DESIGN.md](../../../docs/DESIGN.md) 第 4、15.3、25.5 与 25.7 节，将已验收的 `POST /api/v1/search/documents`（含多语言向量、无答案门限、实时权限过滤与显式排除词）接入前端全站搜索页，且不改变数据库表结构。

## Goals / Non-Goals

**Goals:**
- 零数据库迁移，为 `DocumentHit` 批量富化前端展示与跳转所需的实时导航元数据（封面、备注、评分、物化 `workId`、漫画 `source`/`sourceItemId`）。
- 搜索页默认维持既有低延迟目录检索（零模型开销），提供清晰、克制的模式切换（「目录快搜 / 智能剧情」）与字面排除词输入栏（最多 8 个），全部状态同步 URL 支持刷新与浏览器前进后退。
- 复用全站 `AnimePosterCard`、收藏 Hook 与液态玻璃风格，确保明暗双主题与移动端（390px）不溢出。

**Non-Goals:**
- 不在前端增加 RAG 问答聊天界面（问答待对话模型选型后另议）。
- 不修改现有 `/api/v1/catalog-items` 与 `/api/v1/manga-discovery/search` 接口行为。
- 不把自然语言否定短语解析为排除词；排除词由用户在排除词输入框中显式添加。

## Decisions

### D1：结果层按主键批量富化（零迁移、不陈旧）
- 在 `SearchDocumentRepository` 新增 `loadHitMetadata(List<Candidate> hits)`：仅对最终返回结果集（`<= 50` 条）按 `doc_type` 分组收集 UUID，最多执行 2 次批量查询：
  - `ANIME_CATALOG`：按 `e.id = ANY(?)` 关联 `external_catalog_items e LEFT JOIN bangumi_subjects b`，读取 `cover_url`、`bangumi_subject_id`、`work_id`、`remarks`、`rating`。
  - `MANGA_CATALOG`：按 `id = ANY(?)` 查询 `manga_catalog_items`，读取 `source`、`source_item_id`、`cover_url`、`remarks`。
- `HybridDocumentSearchService.DocumentHit` 追加 6 个可空字段（`coverUrl`、`remarks`、`rating`、`workId`、`source`、`sourceItemId`），并保留 7 参兼容构造，确保既有单测与 JSON 消费方零破坏。
- 若某些合成测试文档在底层目录表中无对应行，富化结果为空记录（全部新字段 `null`），不报错、不丢弃命中。

### D2：前端模式分流与 URL 同步
- URL 查询参数约定：
  - `q`：搜索关键词
  - `mode`：`fast`（默认，省略参数时等价于 `fast`）或 `smart`（结构化混合检索，策略 `hybrid_rerank`）或 `lexical`（结构化字面 + 排除词，零模型）
  - `exclude`：逗号分隔的排除词列表（最多 8 个，每个去空白后 `<= 60` 字符，与后端 `@Size(max = 8)` / `@Size(max = 60)` 契约严格对齐）
- 模式分流规则：
  - 当 `mode === 'fast'` 且 `excludeTerms.length === 0` 时：走既有并行目录搜索（零 Embedding 推理开销），行为与改造前完全一致。
  - 当 `mode === 'smart'` 或 `mode === 'lexical'`，或在快速模式下添加了排除词时：走 `POST /api/v1/search/documents`（当用户在 `fast` 模式下添加排除词时自动切到 `lexical` 或 `smart` 策略；更清晰的交互是把排除词入口放在搜索条下方可展开/常驻轻量栏，添加排除词后若当前为 `fast` 自动以结构化检索执行并在顶部标明「已启用排除词」）。
- 503 显式处理：当 `mode === 'smart'` 收到 `ApiError` `status === 503`（`SEMANTIC_UNAVAILABLE`）时，明确提示「当前环境未启用语义模型」，提供一键切换为「字面排除检索（`mode=lexical`）」或「目录快搜（`mode=fast`）」的按钮。
- 命中路由映射：
  - `ANIME_CATALOG`：详情 `/catalog/${targetId}`，播放 `workId ? /works/${workId} : /browse/${targetId}`
  - `MANGA_CATALOG`：若有 `source` 与 `sourceItemId` 跳 `/manga-ext/${sourceItemId}?lang=all&source=${source}&title=${encodeURIComponent(title)}`，否则回退 `/search?q=${encodeURIComponent(title)}`
  - `WORK`：跳 `/manga/${targetId}`
  - `ANIMATION`：跳 `/watch/${targetId}`

## Risks / Trade-offs

- [结构化索引未执行同步时智能剧情结果可能为空] → 前端在智能模式空态文案中提示“智能检索基于站内结构化索引，可尝试更简短关键词或切回目录快搜”，清晰不误导。
- [访客首次直接打开 `/search?q=...&mode=smart` 发 POST 需 CSRF Token] → 应用根组件在 `AuthProvider` `GET /api/v1/me` 返回前处于加载态，`CsrfCookieFilter` 已在首次 GET 响应写下 `XSRF-TOKEN` Cookie，`api.post` 自动附带 `X-XSRF-TOKEN` 头。
