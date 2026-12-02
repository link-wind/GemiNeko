# 外部剧集结构化失败验证

2026-12-02 在隔离 PostgreSQL、RabbitMQ、API 和 Worker 环境复验 [T06 的无视频边界](backend-v2.md#t06-慢源与播放快解)，使用本机合成播放页和 MP4。

| 场景 | 实测结果 |
| --- | --- |
| 模拟空播放页 | 浏览器打开目录剧集，API 的快解转入异步队列。真实 Worker 嗅探结束后，数据库 `jobs` 和播放状态均为 `FAILED / NO_VIDEO_FOUND`，执行次数为 1。无媒体地址写入。 |
| 播放器 | Chromium 显示「当前线路未找到可播放的视频」和「重试解析」。 |
| 成功对照 | 模拟源首次响应空页面，后续响应含 MacCMS 播放配置。API 创建真实任务，Worker 解析后返回 `SUCCEEDED / mp4`。 |
| 进程协议 | 6 项处理器回归通过，覆盖同次失败清单、清单与退出状态冲突、旧尝试、其他非零退出码及旧清单清除。失败消息使用固定文案。 |
| 构建 | 在 `server/` 执行 `./mvnw -B clean package`，共 119 项通过。Python 解析和协议共 4 项通过，`npm --prefix web run build` 通过。 |

复现使用 [Backend V2 的 T01 隔离方法](backend-v2.md#t01-构建迁移和恢复基线)。创建测试目录及两集，URL 指向环回模拟源，其中一集返回纯 HTML，另一集首次返回空页面、第二次返回包含指向自制 MP4 的 `player_aaaa`。打开各集或发起 `POST /api/v1/external-episodes/{id}/resolve`，以同路径的 GET 轮询并核对 PostgreSQL `jobs`。Python 单测命令为 `processing/.venv/bin/python -m unittest processing.tests.test_external_resolve processing.tests.test_protocol`。

测试覆盖回环模拟源与本机 Chromium。错误原因按 Worker 执行时写入的结果记录，既有失败任务仍保留原记录。
