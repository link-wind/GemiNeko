# 浏览器端 HLS `pLoader` 客户端去广告与服务端代理兜底验证记录

- **验证日期**：2026-12-13
- **关联 OpenSpec 变更**：`add-client-hls-ad-filter`
- **变更范围**：
  - 后端：`CinemaHlsProxyService.java`（拉清单超时下限与搜索单源超时解耦，保持 `6000–8000ms`）
  - 前端：`web/src/lib/hlsAdFilter.ts`、`web/src/components/Player.tsx`、`web/src/pages/CinemaPlay.tsx`、`web/src/components/EpisodePlayerShell.tsx`

---

## 一、问题根因定位（2026-12-12 实机 12 源探测）

对本地已启用的 12 路影视片源逐一调用 `/api/v1/cinema/hls/playlist?...&adFilter=true` 排查后确认：
- **6/12 源**（如巨量、非凡、天堂等）向 Java 后端返回 `HTTP 403`（上游正文明确为 `The region has been denied.`），因服务端出口被片源 CDN 判定为受限地区，而用户浏览器分流直连国内 CDN 可正常 `200 OK` 播放；
- **2/12 源**对老片本身返回上游 `404`；
- **1/12 源**触发 `504` 超时（原代码将代理超时与搜索单源超时 `3500ms` 耦合）；
- **2/12 源**（如魔都资源、如意资源）代理正常，其中魔都资源成功剥离 81 个广告分片（158 秒）。

---

## 二、验收结果汇总

| 验证项 | 验证方式 | 结果 |
| --- | --- | --- |
| 客户端纯 TS 清洗器 6 组核心断言 | `esbuild` 编译 `web/src/lib/hlsAdFilter.ts` 后 Node 执行断言 | **6/6 通过**（Master 透传、SCTE-35、异源不连续块 + RFC 8216 §5.2 AES-128 隐式 `IV=0x...` 补齐、40% 防误删护栏、无广告零修改透传、`pLoader` 回调） |
| 真实片源含广告 `.m3u8` 客户端实测 | 魔都资源 `modum3u8` 真实清单（含 Master → 子 Media 清单） | **通过**：`5,127 → 5,046` 分片，精准剥离 **81 个广告分片 / 158 秒**（`guardAborted=false`），与后端 `HlsPlaylistCleaner` 完全一致 |
| 后端单测、集成测试、路由契约与架构门禁 | `./server/mvnw -f server/pom.xml test -Dtest="Cinema*,*Architecture*,*Route*" -q`（真实 PG 18 容器） | **通过**（退出码 0，零失败、零跳过） |
| 前端 TypeScript 检查与生产构建 | `npm --prefix web run build` | **通过**（`1.99s`，`vendor-hls-*.js` 保持按需懒加载独立分包，MP4 流零额外开销） |
| 本地 API 热重启验证 | `mvnw package` + `launchctl kickstart -k gui/$(id -u)/com.mangashelf.dev.api` + `/api/v1/cinema/capabilities` | **通过**（返回 `200 OK`，`enabledSourceCount: 36`） |
| OpenSpec 严格校验 & Diff 检查 | `openspec validate --all --strict` + `git diff --check` | **通过** |

---

## 三、已知限制与运行说明

1. **浏览器端去广告依赖片源 CDN 支持 CORS**：绝大多数 MacCMS / 动漫 HLS CDN 允许跨域 `GET .m3u8` 与分片；若极少数影视 CDN 未返回 `Access-Control-Allow-Origin`，`CinemaPlay` 会在 `client` 模式首次致命错误后自动无感切至 `proxy`（站内去广告清单代理），若代理仍受限再回退 `direct` 原始直连。
2. **iOS Safari 原生 HLS**：无 MSE 环境（`!Hls.isSupported()`）时 `Player.tsx` 走原生 `<video src>` 播放，不经 `hls.js pLoader`；若触发致命错误，影视页仍会自动切至站内 `proxy` 清单代理完成服务端去广告。
3. **仅去除切片插播广告**：针对视频画面内硬编码的跑马灯水印或赌博字幕（已压制进正片视频帧），清单级去广告无法消除（需换用更干净片源）。
