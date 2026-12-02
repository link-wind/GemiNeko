## 1. Controller 裸 SQL 清零与 SEO 拆解

- [x] 1.1 提取 `MangaProgressRepository`，移除 `MangaProgressController` 的 `JdbcTemplate` 依赖
- [x] 1.2 提取 `SeoRepository` 与 `SeoRenderService`（含 `@PreDestroy` 关闭 `HttpClient`），将 `SeoController` 瘦身为纯 HTTP 控制器，并更新 `SeoControllerTest`

## 2. BangumiService 职责拆解

- [x] 2.1 提取 `BangumiTitleMatcher` 与 `BangumiCalendarIcs`，承接全部无状态解析、标题匹配与 `.ics` 导出逻辑
- [x] 2.2 提取 `BangumiRepository` 收口 `bangumi_subjects` 与相关目录更新 SQL，移除 `BangumiService` 中的 `JdbcTemplate` 依赖并保持对外契约兼容

## 3. 门禁收紧、验证与归档

- [x] 3.1 收紧 `ArchitectureRulesTest`：全仓 Controller 零 `JdbcTemplate` 豁免，新增 `BangumiService` 禁直连 `JdbcTemplate` 规则，补充针对新组件的单元测试
- [x] 3.2 运行全量后端测试与 OpenSpec 校验，撰写 `docs/validation/decompose-seo-progress-and-bangumi.md` 并归档变更
