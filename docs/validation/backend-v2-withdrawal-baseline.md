# 后端 V2 T04 下架闭环基线

2026-12-02 在本机隔离的 `ms-v2-t04` Compose 项目验证提交 `a322fde`。API 与 Worker 使用 T01 构建的 Jar，依赖 PostgreSQL、RabbitMQ、Redis 和 SeaweedFS。API 绑定 `127.0.0.1:28160`，签名有效期由实验配置设为 20 秒。测试仅使用两份自制的两页 CBZ，禁用隔离库内的外部源和 Bangumi 后台同步。

## 验证步骤

1. 分别建立内容所有者和普通读者。所有者经上传、Worker 解析、章节发布与作品发布流程，公开主样本和对照作品。
2. 由管理员调用 `POST /api/v1/admin/search-documents/sync?embed=false`。访客与普通读者各做两轮作品列表、详情、页面和结构化搜索读取，以预热重复访问路径。两者均能查到两个作品并读取签名页面。普通读者另行请求页面资产的签名并读图。
3. 所有者仅撤回主样本。立即核对两种身份下的原路径，再用 HTTP 直连存储重新请求撤回前签发的链接。过期时刻之后约 1.5 秒发出独立 GET。
4. 对照 PostgreSQL 中主样本的作品状态和结构化索引的公开状态。保留陈旧索引供 T05 复验。

## 结果

| 检查 | 撤回后访客 | 撤回后普通读者 |
| --- | --- | --- |
| `GET /api/v1/works` | 主样本消失，对照保留 | 主样本消失，对照保留 |
| `GET /api/v1/works/{id}` | 404 | 404 |
| `GET /api/v1/chapter-revisions/{id}/pages` | 404 | 404 |
| `POST /api/v1/assets/{id}/access` | 401，该请求需登录，撤回前也是 401 | 由撤回前成功签发变为 404 |
| `POST /api/v1/search/documents`，字面召回 | HTTP 200，仍命中主样本与对照 | HTTP 200，仍命中主样本与对照 |

撤回事务后，`works.status` 为 `WITHDRAWN`，`search_documents.is_public` 仍为 `true`。撤回前取得的同一签名 URL 在撤回后立即读图返回 200，在标记的过期时刻后约 1.5 秒返回 403。后者验证存储拒绝过期签名。此前已取得的本地副本仍受客户端缓存与存储行为影响。

## 结论与后续验收

作品目录、页面清单与新资产签发在本样本中即时应用撤回。结构化搜索的数据源仍沿用同步时写入的授权快照。字面召回已用实际 API 复现，向量召回有相同谓词，基线未启动嵌入模型。T05 应在旧索引仍存在时验证两个查询分支均依据当前来源授权召回，并确认对照作品持续可发现。实验覆盖单实例和一条自有漫画链路。生产环境默认签名配置、动画及第三方内容在此实验之外。

- [目录撤回和页面校验](../../server/src/main/java/com/mangashelf/catalog/CatalogService.java)
- [资产读授权](../../server/src/main/java/com/mangashelf/storage/AssetAccessService.java)
- [索引同步时计算公开状态](../../server/src/main/java/com/mangashelf/retrieval/SearchDocumentSyncService.java)
- [结构化字面与向量召回](../../server/src/main/java/com/mangashelf/retrieval/SearchDocumentRepository.java)
