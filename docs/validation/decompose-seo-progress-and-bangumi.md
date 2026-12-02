# Wave 1-B 验证报告：清零 Controller 裸 SQL 与拆解 SEO / Bangumi 巨类

> 变更：`decompose-seo-progress-and-bangumi`
> 日期：2026-12-02
> 环境：macOS / OpenJDK 25.0.5.0.3 / Spring Boot 4.1.2 / Docker Desktop 29.4.1 / ArchUnit 1.4.2
> 范围：零 Flyway DDL 变更、零外部 HTTP API 变更，100% 保持 Web 前端、搜索引擎/AI 爬虫、日历订阅与 MangaWeaver CLI 兼容。

---

## 1. 结构收敛实测对比

| 指标 | Wave 1-A 后基线 | Wave 1-B 实测结果 | 备注 |
| --- | --- | --- | --- |
| Controller 直连 `JdbcTemplate` | 2 处（`SeoController`、`MangaProgressController`） | **0 处** | `ArchitectureRulesTest.controllersMustNotDependOnJdbcTemplate` 零豁免锁死 |
| `BangumiService` 直连 `JdbcTemplate` | 1 处（散落 `bangumi_subjects` 与 `external_catalog_items` SQL） | **0 处** | 全部收口至 `BangumiRepository` 并由 ArchUnit 锁死 |
| `MangaProgressController.java` 行数 | 151 行 | **79 行**（`-47.7%`） | 新增 `MangaProgressRepository.java`（116 行） |
| `SeoController.java` 行数 | 1,405 行 | **174 行**（`-87.6%`） | 新增 `SeoRepository.java`（334 行）、`SeoRenderService.java`（989 行，含 `@PreDestroy` 关闭 `HttpClient`） |
| `BangumiService.java` 行数 | 1,597 行 | **960 行**（`-39.9%`） | 新增 `BangumiRepository.java`（277 行）、`BangumiTitleMatcher.java`（412 行）、`BangumiCalendarIcs.java`（73 行） |
| 全仓 > 1,000 行 Java 文件数 | 2 个 | **0 个** | 最大单文件降至 989 行（`SeoRenderService`） |

---

## 2. 自动化验证结果

### 2.1 全量后端测试与 ArchUnit 门禁

```bash
JAVA_HOME="/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home" \
  server/mvnw -f server/pom.xml -B clean test
```

- **结果**：`Tests run: 137, Failures: 0, Errors: 0, Skipped: 0`（总耗时 `53.516 s`，退出码 `0`）。
- **新增 / 增强用例**：
  - `com.mangashelf.ArchitectureRulesTest`（6/6 通过）：移除全部 Controller `JdbcTemplate` 豁免；新增 `bangumiServiceMustNotDependOnJdbcTemplate()`；16 处冻结跨模块 Repository 基线零新增、零残留。
  - `com.mangashelf.external.manga.MangaProgressControllerTest`（3/3 通过）：验证首次写入封面回退、乐观锁版本冲突返回 `409 PROGRESS_CONFLICT` 附带 `current` 快照、以及 `limit` 边界钳制。
  - `com.mangashelf.external.SeoControllerTest`（7/7 通过）：全部改为经 `SeoController(new SeoRenderService(new SeoRepository(jdbc)))` 装配验证。
  - `BangumiTitleMatchTest`、`BangumiCoverCacheTest`、`BangumiEnrichAndIcsTest` 全部零改动通过。
- **真实容器集成测试（全量通过）**：`WorkerLeaseFencingIT`、`OutboxReliabilityIT`、`HybridSearchBenchmarkIT`。

---

## 3. 已知限制与后续波次衔接

- **待进一步按需拆解项**：`SeoRenderService`（989 行，主要含 HTML/JSON-LD 字符串模板）与 `BangumiService`（960 行，含封面代理/日历同步/AniList 高清回填编排）已与 SQL 和无状态算法完全解耦；若后续需要进一步压低单类体积，可在 Wave 2 与 Resilience4j 外部源韧性改造同步拆出 `BangumiHttpClient` / `IndexNowClient`。
- **回滚方案**：零数据库迁移、零外部 API 变更，可随时 `git revert` 无损回退。
