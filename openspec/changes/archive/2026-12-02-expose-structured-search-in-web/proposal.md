## Why

后端 `POST /api/v1/search/documents` 已完成多语言 384 维语义模型升级、跨语言无答案门限、实时权限过滤与字面排除词（`excludeTerms`），但全站搜索页 [Search.tsx](../../../web/src/pages/Search.tsx) 仍仅调用常规目录与漫画发现接口，读者无法在网页中使用剧情语义检索、字面排除词或站内作品/动画直达能力；同时 `DocumentHit` 尚缺少漫画源跳转所需的 `source`/`sourceItemId` 与封面等富化字段。依据 [DESIGN.md](../../../docs/DESIGN.md) 第 4、15.3、25.5、25.7 节，本变更将已验收的结构化高级检索打通到前端搜索页。

## What Changes

- 后端在 `HybridDocumentSearchService` 对最终返回的少量命中记录按主键批量富化展示与导航元数据（封面、评分、更新备注、物化 `workId` 及漫画 `source`/`sourceItemId`），零数据库迁移，宽容缺失关联行且不改变已有字段与权限边界。
- 前端全站搜索页 [Search.tsx](../../../web/src/pages/Search.tsx) 保留「快速目录搜索」为默认零模型模式，新增「智能剧情搜索」模式切换与最多 8 个字面排除词管理（同步 URL `?mode=` 与 `?exclude=`），支持全部/番剧/漫画/站内作品/站内动画分栏、剧情片段摘要、原海报卡收藏/直达及模型未配置（503）时的显式提示与字面模式切换。
- 补齐后端富化与集成测试，完成真实构建、测试与 OpenSpec 归档验收。

## Capabilities

### New Capabilities

### Modified Capabilities

- `content-retrieval`: 要求结构化检索响应为不同类型命中提供可跳转的导航与展示元数据（含漫画目录源标识），且缺失关联行时安全降级为可空字段。
- `web-ui`: 扩展全站搜索页契约，支持默认目录检索与智能剧情语义检索显式切换、字面排除词同步至 URL、保持竞态丢弃与 503 显式提示。

## Impact

- 影响范围：`server/src/main/java/com/mangashelf/retrieval/{SearchDocumentRepository,HybridDocumentSearchService}.java`、`server/src/test/java/com/mangashelf/retrieval/`、`web/src/pages/Search.tsx`、`web/src/styles/pages.css`、`docs/DESIGN.md`、`docs/validation/expose-structured-search-in-web.md`。
- 不改动数据库表结构，不破坏现有 `/api/v1/search/documents` 既有 JSON 字段及默认目录搜索行为。
