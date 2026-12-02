# Wave 1-A 验证报告：模块边界门禁、依赖解环与运行时资源治理

> 变更：`enforce-module-boundaries-and-resource-hygiene`
> 日期：2026-12-02
> 环境：macOS / OpenJDK 25.0.5.0.3 / Spring Boot 4.1.2 / Docker Desktop 29.4.1 / ArchUnit 1.4.2
> 范围：零 Flyway DDL 变更、零外部 HTTP API 变更，100% 保持 Web 前端与 MangaWeaver CLI 兼容。

---

## 1. 架构与治理指标前后对比

| 治理维度 | Wave 0 审计基线 | Wave 1-A 实测结果 | 门禁保护方式 |
| --- | --- | --- | --- |
| 顶层模块 2-节点循环依赖 | 4 组 | **1 组**（仅余已登记的 `config <-> identity`） | `ArchitectureRulesTest.noTopLevelModuleCyclesExceptRegisteredConfigIdentity` |
| 顶层模块 3-节点传递循环 | 2 组 | **0 组** | 同上 |
| `ingestion` 反向依赖业务模块 | 3 处（`VerifyJobHandler` / `ChapterParseHandler` / `ScheduledSyncService`） | **0 处** | `ArchitectureRulesTest.ingestionMustNotDependOnBusinessModules` |
| 跨模块直写业务表 | 1 处（`external.CatalogItemWriter -> works`） | **0 处** | `ArchitectureRulesTest.catalogItemWriterMustNotWriteWorksViaJdbcTemplate` |
| Controller 直连 `JdbcTemplate` | 2 处（`SeoController` / `MangaProgressController`） | 2 处（精确冻结，待 Wave 1-B 拆分） | `ArchitectureRulesTest.controllersMustNotDependOnJdbcTemplateExceptFrozenBaseline` |
| 跨模块直连 `Repository` | 26 处 | **16 处**（精确冻结且禁留陈旧白名单） | `ArchitectureRulesTest.noNewCrossModuleRepositoryDependenciesBeyondFrozenBaseline` |

---

## 2. 运行时缺陷修复清单

1. **SSE 虚拟线程执行器泄漏**：`ingestion.JobEventsStream` 由每次 `stream()` 新建未关闭的 `Executors.newVirtualThreadPerTaskExecutor()` 改为类级共享执行器 + `@PreDestroy` `shutdownNow()`。
2. **自建线程池缺优雅停机**：为 `ingestion.JobExecutor`（`heartbeatPool`）、`external.BangumiService`（`warmupExecutor` + `httpClient.close()`）、`external.manga.MangaDiscoveryService`（`executor`）补充 `@PreDestroy` 释放。
3. **短生命周期 `HttpClient` 未关闭**：`external.manga.MangaCatalogSyncHandler` 的 `syncCopyManga` 与 `syncTencent` 改用 `try (HttpClient client = ...)`，每次同步完成即刻回收 SelectorManager 线程与连接。
4. **Redis 分布式锁误删风险**：`config.SharedCacheHelper.unlock(key, token)` 由无条件 `redis.delete(key)` 升级为原子 Lua CAS 校验删除（`if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end`），并保留空键/空令牌短路与异常降级语义。
5. **高频重复构造 Jackson Mapper**：`retrieval.SearchController` 与 `external.ExternalRepository` 改为注入 Spring 托管 `ObjectMapper`；`config.SharedCacheHelper` 改为类级共享静态 `JsonMapper`。
6. **Spring AMQP 过时 API**：`ingestion.JobDispatcher` 将 `confirm.isAck()` 替换为 Java record 访问器 `confirm.ack()`。

---

## 3. 自动化验证结果

### 3.1 全量后端测试与 ArchUnit 门禁

```bash
JAVA_HOME="/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home" \
  server/mvnw -f server/pom.xml -B clean test
```

- **结果**：`Tests run: 133, Failures: 0, Errors: 0, Skipped: 0`（总耗时 `52.476 s`，退出码 `0`）。
- **新增用例**：
  - `com.mangashelf.ArchitectureRulesTest`（5/5 通过；日志实测 `Detected Java version 25.0.5.0.3`）。
  - `com.mangashelf.config.SharedCacheHelperTest`（3/3 通过：校验 Lua CAS 脚本文本与参数、空值短路、Redis 故障降级计数）。
- **真实容器集成测试（全量通过）**：
  - `WorkerLeaseFencingIT`（PostgreSQL 18 + RabbitMQ 4，租约互斥与 Fencing 校验）
  - `OutboxReliabilityIT`（PostgreSQL 18 + RabbitMQ 4，Outbox 故障重试与投递可靠性）
  - `HybridSearchBenchmarkIT`（PostgreSQL 18 + pgvector + 本地多语言 ONNX E5 模型）
- **过时 API 检查**：执行 `clean test -Dmaven.compiler.showDeprecation=true` 后检索编译输出，`JobDispatcher.java` 已零过时警告（全仓剩余过时警告均为 Jackson 3 的 `JsonNode.asText()`，不属本波次范围）。

---

## 4. 已知限制与后续波次衔接

- **存量 16 处跨模块 `Repository` 依赖与 2 个 Controller 裸 `JdbcTemplate`**：已通过 `ArchitectureRulesTest` 精确白名单锁死；后续 Wave 1-B（拆解 `SeoController`、`MangaProgressController`、`BangumiService`）与 Wave 2 将逐步移除并同步收紧白名单。
- **`config <-> identity` 唯一残留循环**：源于 `config.RequestObservabilityFilter` 读取 `identity.CurrentUser`，已显式登记在 `ADR-001` 与 `ArchitectureRulesTest` 中，后续可通过请求属性解耦消除。
- **回滚方案**：本变更未触及任何数据库迁移文件或 HTTP 协议字段，可直接通过 `git revert` 无损回滚。
