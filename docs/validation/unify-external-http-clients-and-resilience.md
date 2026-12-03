# Wave 4-A 验证记录：统一 ExternalHttpClients 工厂与全外部源韧性覆盖

- **验证日期**：2026-12-03
- **关联 OpenSpec**：`unify-external-http-clients-and-resilience`
- **环境**：macOS / OpenJDK `25.0.5` / Spring Boot `4.1.2` / PostgreSQL 18 (`pgvector/pgvector:pg18`) / RabbitMQ 4 (`rabbitmq:4-management`)

---

## 1. 验证命令与结果汇总

| 检查项 | 命令 | 实测结果 |
| --- | --- | --- |
| 生产代码零裸 `HttpClient` 核查 | `grep -rn "HttpClient\.newBuilder(\|HttpClient\.newHttpClient(" server/src/main/java/` | 仅 `config/ExternalHttpClients.java` 1 处（17 处业务点全部迁移清零） |
| Java 25 全量后端测试（含容器 IT） | `DOCKER_CONFIG=<tmp> JAVA_HOME=<jdk25> server/mvnw -f server/pom.xml -B test` | **213/213 通过**（0 失败、0 错误、0 跳过，总耗时 `01:32 min`） |
| ArchUnit 架构门禁 | `ArchitectureRulesTest`（含第 8 条 `onlyExternalHttpClientsMayCreateHttpClients`） | **8/8 通过**（零例外） |
| OpenSpec 严格校验 | `openspec validate --all --strict` | 通过 |

---

## 2. 核心验证场景与覆盖证据

1. **统一客户端缓存、代理语义与安全脱敏（`ExternalHttpClientsTest`，8/8 通过）**：
   - 同规格（超时/重定向/协议版本/代理模式与主机大小写）复用到同一 `HttpClient` 实例，不同规格隔离缓存；
   - 严格代理校验拒绝非 `http` 协议、缺端口、含 `userInfo`、含非根路径/query/fragment，且不挂载原始 `URI.create` cause，杜绝明文凭据泄入异常栈；
   - 可选代理支持无协议 `host:port`、默认端口 80，以及 Docker 环境下 `127.0.0.1` / `localhost` / `[::1]` 结构化改写为 `host.docker.internal`；
   - 宽容代理遇到含凭据非法串时脱敏日志并降级直连 `NO_PROXY`；
   - 并发 `getOrCreate` 与 `close()` 竞争后 `activeClientCount() == 0`，二次关闭幂等，关闭后拒绝新创建。
2. **断路器状态机、HTTP 状态分类与并发安全（`ProviderResilienceGuardTest`，7/7 通过）**：
   - `executeHttp` 精确区分 `2xx-3xx`（成功）、非 429 的 `4xx`（不误熔断且释放 `HALF_OPEN` 探针位）、`429`/`5xx`（推进断路器同时原样返回 `HttpResponse`）；
   - `HALF_OPEN` 探针抛出 `Error` 时 `finally` 兜底释放探针位，不再永久锁死 `CIRCUIT_OPEN`；
   - `CLOSED` 周期迟到响应携带旧 `epoch`，无法重置随后打开的 `OPEN` 断路器；
   - `enabled=false` 开关旁路拦截且仍准确记录 Micrometer 指标。
3. **在线流量与后台同步隔离、503 透传与批处理保护（`ExternalResilienceCoverageTest` 5/5 + `MangaResilienceCoverageTest` 6/6）**：
   - `sync:bilibili` 连续 503 打开断路器后，在线 `bilibili` 阅读接口仍保持 `CLOSED` 并低延迟返回；`bilibili` HTTP 404/403 与业务 `code != 0` 不误触发断路；
   - `CopyMangaHttpDetailService`/`CopyMangaHttpReaderService`、`RuleEngine`、`MangaRuleEngine`、`TencentPlainDecoder` 对 404 不误熔断，对连续 503 打开断路器并快速失败不触达上游；
   - `CoverCacheService` 按图床主机隔离（`cover:127.0.0.1` 打开不影响 `cover:lain.bgm.tv`），熔断短路不污染 60s 负缓存；
   - `CatalogSyncHandler` 连续 503 触发 `sync:catalog:127.0.0.1` 熔断后立刻抛出 `TransientJobException("UPSTREAM_CIRCUIT_OPEN")`（900ms 内返回，跳过后续 1000ms 退避）；
   - `CatalogRankingService` 双源熔断时立刻中止循环，不为空转休眠，且绝不为未核查条目写入 `enriched_at = now()`；
   - `MangaCatalogSyncHandler` 在 `sync:tencent` 熔断后立即抛出 `UPSTREAM_CIRCUIT_OPEN` 且不回落调用在线规则源；
   - `ExternalService.parseEpisodes` 与 `MangaSourceController`（`rank`/`sections`/`search`）正确向上透传 HTTP `503 ProviderUnavailableException`。
4. **真实容器端到端与双角色上下文验证**：
   - `OutboxReliabilityIT`、`WorkerLeaseFencingIT`、`DomainEventOutboxIT`、`NotificationWorkflowIT`、`HotspotCacheBroadcastIT`、`WorkerMixedWorkloadIsolationIT`、`VirtualThreadsComparisonIT`、`HybridSearchBenchmarkIT` 等全部 Spring Boot + PG 18 + RabbitMQ 4 集成测试全绿，确认 API / Worker 上下文注入无歧义。

---

## 3. 已知限制

- 本波聚焦 HTTP 客户端收口与外部源韧性覆盖，尚未拆解 `external` 物理子包与 `ExternalController`（按计划在 Wave 4-B 独立执行，确保行为修改与结构搬家分离）。
- `ProviderResilienceGuard` 的并发配额与断路状态仍为单实例内存态（与多实例独立快速失败目标一致）；若后续需要跨实例全局上游限流，可在 Redis 层按需叠加令牌桶。
