# 变更提案：浏览器端 HLS `pLoader` 客户端去广告与服务端代理自动兜底

## Why

实机探测 12 路 MacCMS 片源后发现，当服务端 Java 代理（`/api/v1/cinema/hls/playlist`）拉取上游 `.m3u8` 清单时，超过半数热门片源 CDN（如非凡、巨量、天堂）因出口 IP 地区限制直接返回 `HTTP 403 Forbidden (The region has been denied.)`，导致前端只能触发回退纯直连播放并彻底丢失去广告能力；同时此前搜索单源超时压到 `3500ms` 连带缩短了服务端拉清单超时。

## What Changes

- **前端客户端 HLS 去广告（覆盖影视与动漫全站 HLS 播放）**：
  - 新增纯 TypeScript 清洗器 `web/src/lib/hlsAdFilter.ts`，完整移植 `HlsPlaylistCleaner` 的保守广告剔除规则（SCTE-35 `CUE-OUT..CUE-IN`、显式广告路径段、≤90s 异源/异目录不连续段、40% 防误删护栏以及 RFC 8216 §5.2 AES-128 隐式 IV 保护），并提供 `hls.js` 自定义 `pLoader` 工厂。
  - `Player.tsx` 支持 `hlsAdFilter` 选项，在 `hls.js` 接收清单文本的瞬间直接在浏览器内存完成广告清洗（使用用户浏览器自身网络出口，绕开服务端 403 地区拦截且少一跳代理延迟）。
  - `CinemaPlay.tsx`（影视播放页）开启「去广告」时优先走**浏览器直连 + 客户端 `pLoader` 清洗**，遭遇浏览器直连/CORS 致命错误时自动回退**站内受控 `.m3u8` 清洗代理**，代理仍失败时再回退原始直连，并如实展示去广告模式与已剔除广告时长。
  - `EpisodePlayerShell.tsx`（番剧/动漫播放页）对 HLS 流同步开启「去广告」开关与客户端 `pLoader` 就地清洗（支持一键开关、异常自动回退原流并展示已跳过广告时长），MP4 直连流不受影响。
- **后端超时解耦**：
  - `CinemaHlsProxyService` 将拉清单超时下限固定为 `6000ms`（上限 `8000ms`），不再受搜索单源超时（`3500ms`）调优影响。
