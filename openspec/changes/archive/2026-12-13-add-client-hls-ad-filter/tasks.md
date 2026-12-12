# 实施任务清单：浏览器端 HLS `pLoader` 客户端去广告与服务端代理兜底

- [x] 1.1 后端 `CinemaHlsProxyService` 将拉清单超时下限与搜索超时解耦，保持 `6000–8000ms`
- [x] 1.2 前端新增 `web/src/lib/hlsAdFilter.ts`：纯 TS 广告切片清洗器（含 SCTE-35、显式广告路径、≤90s 异源不连续块、40% 防误删护栏、RFC 8216 §5.2 AES-128 隐式 IV 补齐）及 `hls.js` 自定义 `pLoader` 工厂
- [x] 1.3 更新 `web/src/components/Player.tsx`、`web/src/pages/CinemaPlay.tsx` 与 `web/src/components/EpisodePlayerShell.tsx`：接入 `hlsAdFilter` `pLoader`，影视实现 `client → proxy → direct` 自动兜底链、动漫 HLS 同步支持去广告开关与异常回退原流，并展示实时已剔除广告秒数
- [x] 1.4 编写客户端清洗器真实用例自测（含魔都资源真实含广告 `.m3u8` 与 AES-128 隐式 IV 场景）、跑后端测试与前端构建、热重启本地 API 并归档提交
