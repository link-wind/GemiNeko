# Backend V2 T02 兼容验证

2026-12-02 从基线 `a322fde` 出发，在独立 Compose 项目 `ms-v2-t02` 的 PostgreSQL 18、Redis、RabbitMQ 和 SeaweedFS 上验证。API、前端预览和合成上游分别绑定回环端口 28120、28121、28122。样本为自绘两页漫画和本地合成的 12 秒 MP4。浏览器与应用的外部来源请求隔离于本地实验网络，不纳入上游可用性评估。

## ID、入口与写入归属

API 路径以下均省略 `/api/v1`。

| 目标 | 稳定标识与入口 | 写入归属 |
|---|---|---|
| 站内作品 | `works.id`，章节 `chapters.id`，固定版 `chapter_revisions.id`。作品详情 `/works/{id}`，旧阅读链接 `/read/{revisionId}?chapter={chapterId}&resume={page}`。 | `CatalogRepository` 写作品、章节与版本，解析 Worker 通过目录仓储登记派生页。`LibraryRepository` 写 `reading_progress`，键为用户与章节，保存版本 ID 和页码。 |
| 外部漫画 | 收藏、阅读进度用 `(source,mangaId)`，章节 ID 作为该源的字符串。旧阅读链接 `/manga-ext/read/{chapterId}?source={source}&mangaId={mangaId}`。站内漫画目录 UUID 是检索用标识，目录同步按 `(source,source_item_id)` 更新。 | `MangaCatalogRepository` 和目录同步任务写 `manga_catalog_items`。`MangaProgressController` 写 `external_manga_progress`，键为用户、来源与漫画 ID。 |
| 外部番剧和绑定作品 | 目录 `external_catalog_items.id` 和剧集 `external_episodes.id` 都为 UUID。目录入口 `/catalog/{id}`、`/browse/{itemId}/{episodeId}`，旧作品绑定入口 `/works/{workId}/external/{episodeId}`。 | `ExternalCatalogRepository`、`CatalogItemWriter` 和元数据补齐环节更新目录及映射。`ExternalRepository` 写剧集和观看进度。目录以用户、目录和集号保存进度，独立作品以用户、作品和集号保存，切线路共享位置。 |
| 收藏与历史 | `/me/favorites`、`/me/history`、`/me/continue`。`/shelf` 和 `/history` 仍跳向个人空间。 | `FavoriteRepository` 写单一 `favorites` 表，三种目标互斥且各自唯一。`PersonalHistoryRepository` 从进度聚合历史。 |

## 运行证据

| 场景 | 实测结果 |
|---|---|
| V22 兼容数据升级 | 在 V22 写入旧书架、阅读进度、外部漫画进度与作品绑定番剧进度，再启动当前应用迁移至 V38。新增 16 条迁移均成功。V24 回填保留作品 UUID 和收藏时间，三类收藏重复提交各保留一条，可以筛选，另一账号不可读。 |
| 旧站内阅读 | 作品、章节、固定版本详情及两张图均可读。旧链接实际打开第 2/2 页并解码，保存进度从版本 7 升到 8，旧版本重放返回 409 与当前快照。 |
| 旧外部漫画 | 旧来源、作品、章节字符串按原样解析到经过本地模拟源提供的两页。V23 给存量进度补版本 1，更新到版本 2 成功，旧版本重放返回 409，Chromium 旧链接恢复第 2/2 页。 |
| 旧作品绑定番剧 | V23 给存量外部观看进度补版本 1。旧作品深链接可播放并恢复至约 3.5 秒，旧版本重放返回 409。 |
| 暴露旧目录链接问题 | 基线目录第 2 集物化前后的同一剧集进度 API 均为 6250ms、版本 1。目录再次回读生成两条新剧集 ID，历史仍链接原剧集，Chromium 旧链接停在「正在准备剧集…」。 |
| 暴露存量双侧进度问题 | 合成已物化的旧作品仅在作品表有 3500ms 时，仍能在历史看见，该集播放 API 从目录表读取 0ms。加入更旧的目录快照 9000ms 后，API 读取较旧快照，历史同一集出现两条。 |
| V39 恢复存量进度 | 在原 V38 库使用 Flyway 应用 V39。对同一集，较新的作品侧 3500ms、版本 8 和较旧的目录侧 9000ms、版本 4 归并为 3500ms、版本 9。携带 4 和 8 的请求均返回 409，携带 9 可正常保存至版本 10。仅有作品侧的 4500ms、版本 3 原样回填，历史和续播聚合去重，原始作品表快照留存。 |
| 物化后的旧链接 | 后端为旧目录链接找到同来源、同线路、第 2 集的公开标识，两者读取相同 6250ms 目录进度。Chromium 从旧地址切换至公开标识，实际恢复至约 6.25 秒。其他目录或无公开对应的私有线路返回 404，页面显示明确错误。 |
| 修复后的新物化 | 两个独立登录会话并发导入同一条目，仅一方创建作品，之后重试返回同一作品。目录的原两个剧集 ID 和收藏保留。同一账号从目录及作品第 2 集读取 6250ms，作品续播目标仍为第 2 集，访客无法解析独立的私有作品绑定。 |
| 旧路由及历史接口 | 旧 `/shelf`、`/history` 进入个人空间对应标签，旧收藏与历史可见。`/me/library`、`/me/external-progress` 按 2026-11-13 已归档的端点退役方案返回 404，当前客户端使用上述收藏、历史和按集接口。 |

## 复现和限制

1. 用独立 Compose 项目和空卷起真实依赖，构建工作树。若要重现旧结构，先将 Flyway 目标限定到 V22，再插入样本。使用当前应用的 `--mangashelf.migrate-only=true --spring.flyway.target=22` 时，已提交的 22 条迁移可由数据库查证，但后续应用钩子因按当前结构访问邮箱和租约字段失败。复现旧结构时可将 Flyway 与应用钩子分开运行。
2. 在 V22 使用同一已发布作品、两页已存储对象、原书架收藏和非零进度。通过当前版本迁移到 V38 后，以 `GET /me/favorites`、`GET /me/reading-progress/{chapterId}`、`GET /me/manga-progress`、`GET /me/episode-progress?episodeId={id}` 核对 ID 和位置。进度分别用当前及过期版本提交。
3. 在 V38 先为目录第 2 集记进度，保存深链接，物化后再次拉取目录剧集并打开旧链接。另为唯一对应目录的已物化作品准备仅作品侧快照和双侧冲突快照。应用 V39 后使用同一浏览器操作、两套旧版本写入，以及两个登录会话并发物化复验。两表原始样本位置用关闭浏览器后再加的固定时间戳保持可辨识。
4. 前端执行 `npm --prefix web run build` 通过，保留已有大包体积提示。后端 `./mvnw -q -DskipTests package` 通过并用于上述实测。合并工作树的中间一次全量测试中，112 项里 T05 检索权限基准有一项失败，该结果交由后续整体验收复测。OpenSpec 严格校验和 `git diff --check` 通过。

V39 只回填作品能唯一确定目录归属的进度，保留作品表的原始行，可回滚应用版本。旧实现会恢复原来的历史展示行为。旧链接已失去公开线路对应时显示明确错误。验证基于隔离合成数据，未验证生产历史数据分布或容量。
