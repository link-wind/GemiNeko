## 1. 后端结构化检索导航元数据富化

- [x] 1.1 在 `SearchDocumentRepository` 新增按主键批量查询 `external_catalog_items` 与 `manga_catalog_items` 展示/导航元数据的 `loadHitMetadata`（宽容缺失行，空集合不发 SQL）
- [x] 1.2 在 `HybridDocumentSearchService.DocumentHit` 补充 `coverUrl`、`remarks`、`rating`、`workId`、`source`、`sourceItemId` 字段并在返回前批量富化，不破坏既有字段与权限过滤
- [x] 1.3 补充单测与 `HybridSearchBenchmarkIT` 集成断言，验证番剧/漫画目录命中的导航字段富化及缺失行降级

## 2. 前端全站搜索页接入结构化高级检索

- [x] 2.1 升级 `web/src/pages/Search.tsx`，新增「目录快搜 / 智能剧情」模式切换、字面排除词胶囊管理（最多 8 个）与 URL 参数同步（`mode`/`exclude`），保持过时请求丢弃与 503 显式降级提示
- [x] 2.2 在智能检索结果区渲染全分类计数 Tab（全部/番剧/漫画/站内作品/站内动画）、带剧情摘要片段的统一海报卡与直达详情/播放/收藏交互，并补充 `web/src/styles/pages.css` 明暗主题与移动端适配样式

## 3. 全量验证、文档同步与归档

- [x] 3.1 运行后端全量测试（单测 + IT）与前端 `npm --prefix web run build` 验证，同步 `docs/DESIGN.md` 第 25.8 节与 `README.md`
- [x] 3.2 写入 `docs/validation/expose-structured-search-in-web.md` 并执行 `openspec archive` 与全库严格校验
