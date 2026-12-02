# Backend V2 消费链路基线（T03）

实测日期为 2026-12-02。代码基线为 `a322fde`，按 [DESIGN 第 14、21 节](../DESIGN.md) 验证在线阅读、播放、进度和媒体交付。部署在 Apple Silicon Mac 上，使用独立的 `ms-v2-t03` Compose 项目运行 PostgreSQL、RabbitMQ、Redis 和 SeaweedFS。从本机构建产物启动 Java API、Worker 和 Vite Preview，通过同源代理把 `/api` 转到测试 API，把 `/media` 转到测试桶。

## 功能链路

| 场景 | 实测 |
| --- | --- |
| 漫画读到末页后续读 | 合成两页 CBZ，以倒序文件名上传。Worker 解析后页面顺序为 1、2。第 2 页对象 HTTP 200，Pillow 与 Chromium 均可解码。浏览器从第 1 页按右方向键到第 2 页，保存页码 2、版本 1。返回漫画详情并点「继续阅读」，重新显示第 2 页。 |
| 动画播放后续播 | 合成 640×360、12 秒 H.264/AAC MP4，体积 186,722 B。真实 Worker 验证后绑定漫画第 1–2 页并发布。视频 Range 请求返回 206，前 1,000 字节完整。浏览器播放后暂停，保存 4,542 ms，重开后观察到视频位置为 4.561 秒，且播放进度绑定当前版本。 |
| 收藏后同步新集 | 回环 MacCMS 模拟源初始返回第 1 集。管理员触发全量任务，读者收藏目录条目并保存第 1 集观看进度。模拟源新增第 2 集，管理员触发增量任务。两次任务均成功，第 1 集 ID 保持稳定，追更返回 `watchedOrdinal=1`、`latestOrdinal=2`、`newEpisodes=1`。 |
| 失败提示 | 未校验的动画发布请求返回 409。打开不存在的章节版本和动画时，浏览器分别显示「章节版本不存在。」和「动画不存在。」。 |

## 首图与首帧

Chromium 156.0.8078.4 无头运行，分辨率为 1280×900，测试允许自动播放。从导航开始计时，首图以阅读页原图的 `Image.decode()` 完成为准，首帧以 `requestVideoFrameCallback` 首次回调为准。每对样本先在新建浏览器上下文访问，再从站内其他页面回访，保留同一上下文的浏览器缓存。服务端保持运行，各测 3 对。

| 指标 | 冷访问样本（ms） | 冷访问中位数（ms） | 暖访问样本（ms） | 暖访问中位数（ms） |
| --- | --- | ---: | --- | ---: |
| 首图 | 440.9 / 379.1 / 378.6 | 379.1 | 349.7 / 350.9 / 420.8 | 350.9 |
| 首帧 | 730.7 / 404.1 / 407.5 | 407.5 | 375.4 / 362.7 / 347.1 | 362.7 |

结果仅描述这一套回环环境、合成素材与浏览器配置。暖访问允许复用缓存，该测量未分解 HTTP 缓存、连接复用和模块加载各自的影响。

## 供 T06 使用的慢源对照

为同一目录追加第 3 集，模拟播放页每次等待 7 秒才返回无视频的 HTML。调用 `POST /external-episodes/{id}/resolve` 后 **12,276.6 ms** 才拿到 `QUEUED`。慢请求进行时，健康直链解析和站内作品详情分别耗时 **3.9 ms**、**6.5 ms**，故障前分别为 22.8 ms、5.8 ms。每种情况只有一次请求，用于确认当时健康路径仍能响应。

同步解析依次等待至多两次 6 秒的页面读取，中间间隔 250 ms，媒体地址提取成功后还可能再做一次 HEAD。测试命中的是页面读取超时后进入异步队列的路径。 [快解器](../../server/src/main/java/com/mangashelf/external/FastPlaybackResolver.java) · [解析入口](../../server/src/main/java/com/mangashelf/external/ExternalService.java)

异步任务最终返回 `FAILED/UNEXPECTED`。该次 Python 任务的结构化结果为 `FAILED/NO_VIDEO_FOUND`，而进程退出码 1 触发了 Java Runner 的异常，解析处理器没有读取该次结构化失败结果。 [Python Runner](../../server/src/main/java/com/mangashelf/ingestion/PythonTaskRunner.java) · [外部解析处理器](../../server/src/main/java/com/mangashelf/external/ExternalResolveHandler.java)

## 复现

1. 按 [T01](backend-v2.md#t01-构建迁移和恢复基线) 启动隔离 API 和 Worker。启动 Vite Preview，将 `/api` 与 `/media` 分别代理到该环境的 API 与对象存储。本轮 API、Vite 和模拟源端口分别为 28140、28141 和 28142。
2. 参考 [M1 漫画冒烟](../../scripts/smoke-m1.sh) 和 [M2 动画冒烟](../../scripts/smoke-m2.sh) 的素材生成与上传流程，制作两页漫画和 12 秒 H.264/AAC MP4。新浏览上下文首次打开时记录首图解码与首视频帧，同上下文再次打开记录暖访问。用相同资源比较各三次，检查末页、Range 和保存后重新进入的进度。
3. 让本机模拟源的目录响应从第 1 集更新到第 2 集，经真实 Worker 同步。慢源对照让另一播放页等待 7 秒再返回空 HTML，同时记录健康直链和站内详情响应。原始计时记录保存在执行机。

首轮运行发现既有 Bangumi 定时任务仍可独立触发。最终计时和功能复验把 Java 外部 HTTP/HTTPS 流量导到本机关闭的代理端口，仅放行回环地址。样本使用程序生成的图片、视频与目录响应。
