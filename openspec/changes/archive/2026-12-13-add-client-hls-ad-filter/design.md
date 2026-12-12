# 技术设计：浏览器端 HLS `pLoader` 客户端去广告与服务端代理兜底

> 遵循 [docs/DESIGN.md](../../../docs/DESIGN.md) 与 [AGENTS.md](../../../AGENTS.md)，零新表、零新端点、零新增第三方依赖。

## 1. 客户端 `hls.js` `pLoader` 清洗设计（`web/src/lib/hlsAdFilter.ts`）

- 复刻后端 `HlsPlaylistCleaner` 全部核心规则：
  1. **Master Playlist 透传**：检测到 `#EXT-X-STREAM-INF:` / `#EXT-X-I-FRAME-STREAM-INF:` 时原样交回 `hls.js`，由 `hls.js` 选择码率后再通过同一 `pLoader` 拉取并清洗子 Media Playlist。
  2. **保守清洗**：剔除 `#EXT-X-CUE-OUT`..`#EXT-X-CUE-IN`、广告路径特征段（`/(ad|ads|advert|adv|guanggao)/`、`[_-]ad\.(ts|m4s|mp4)$`）以及具备明确主内容签名（>50% 时长）时的 ≤90s 异源/异目录 `#EXT-X-DISCONTINUITY` 段。
  3. **RFC 8216 §5.2 加密保护**：当剔除广告导致 `outSeq !== origSeq` 且当前 `#EXT-X-KEY` 为 `AES-128` / `SAMPLE-AES` 且未显式声明 `IV=` 时，自动补齐 `IV=0x<32位十六进制origSeq>`，并在跨越不连续块时重申 `#EXT-X-MAP`。
  4. **防误删护栏**：拟移除总时长超过 40% 或剩余分片数为 0 时自动中止过滤并原样输出清单。
- **`pLoader` 包装器**：继承 `HlsCtor.DefaultConfig.loader`，覆写 `load(context, config, callbacks)` 仅拦截 `manifest` / `level` 字符串响应（以 `#EXTM3U` 开头）并就地替换为清洗后文本，触发 `onCleaned` 回调汇报剔除段数与秒数；任何解析异常均安全回退原清单文本而不破坏播放。

## 2. 播放页三段自动兜底链（`CinemaPlay.tsx`）

当「去广告」开关开启且剧集为 HLS 流时：
1. **`client`（默认）**：直连 `currentEpisode.url` + `hlsAdFilter.enabled = true`，走浏览器出口拉清单并就地清洗，避开服务端地区 403。
2. **`proxy`（自动兜底 1）**：若 `client` 触发致命错误（如部分 CDN 未返回 CORS 响应头），自动切至站内 `/api/v1/cinema/hls/playlist?...&adFilter=true`（关闭客户端清洗）并轻提示。
3. **`direct`（自动兜底 2）**：若 `proxy` 仍致命失败，自动回退未清洗直连；若仍失败则展示错误覆盖层支持一键切线或换源。

当用户手动关闭「去广告」开关时，直接使用 `direct` 原始直连。

## 3. 后端最小改动（`CinemaHlsProxyService.java`）

- 将 `fetchTimeout` 由 `Math.min(Math.max(sourceTimeoutMs, 2000), 6000)` 调整为 `Math.min(Math.max(sourceTimeoutMs, 6000), 8000)`，防止搜索单源超时下调误伤 `.m3u8` 代理兜底成功率。

## 4. 动漫播放壳（`EpisodePlayerShell.tsx`）同步接入

- 仅当 `status?.playKind === 'hls'` 时在 `.watch-dock` 展示「去广告」开关（默认开启，状态持久化至 `localStorage`），并将 `hlsAdFilter={{ enabled: hlsAdEnabled, onCleaned }}` 传入 `<Player />`；
- 若开启客户端清洗的动漫 HLS 流触发致命错误，先自动回退一次原始未清洗流播放（避免误伤特殊源），原始流仍失败再触发既有 `onResolve` 重新解析；
- 若客户端实际剔除了广告切片（`removedSegments > 0`），在顶部元数据条展示「已跳过 Ns 广告」；MP4 直连流零介入、不拉取 `hls.js`。

## 5. 实测与验收记录（2026-12-13）

- **客户端清洗器单元测试（6/6 通过）**：覆盖 Master Playlist 透传、SCTE-35 `CUE-OUT..CUE-IN` 剔除、异源不连续广告块 + RFC 8216 §5.2 无显式 IV 的 AES-128 分片补齐 `IV=0x<32位origSeq>`、40% 防误删护栏中止、零广告清单字节级原样透传，以及 `createAdFilterPlaylistLoader` 回调行为。
- **真实含广告源实测（魔都资源 `modum3u8`）**：Master 清单自动透传，子 Media Playlist 由 `5,127` 个切片精准清洗为 `5,046` 个切片，剔除 **81 个广告切片、共计 158 秒**（`guardAborted=false`），与后端 `HlsPlaylistCleaner` 结果 1:1 一致。
- **构建与回归**：前端 `tsc -b && vite build` 通过（`vendor-hls-*.js` 保持独立按需懒加载分包，未打入主包）；后端 `Cinema*,*Architecture*,*Route*` 全套单测与真实 PostgreSQL 集成测试通过；本地 `com.mangashelf.dev.api` 已重新打包并热重启验证 200 OK。
