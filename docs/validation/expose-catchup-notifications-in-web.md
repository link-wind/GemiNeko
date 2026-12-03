# P0 验证记录：Web 前端接入站内追更通知中心

- **验证日期**：2026-12-04
- **关联 OpenSpec**：`expose-catchup-notifications-in-web`（含 `specs/web-ui/spec.md` 规格增量）
- **改动范围**：仅 `web/` 前端代码（`server/` 与 `processing/` 0 行改动）

---

## 1. 验证命令与结果汇总

| 检查项 | 命令 | 实测结果 |
| --- | --- | --- |
| 前端类型检查与生产构建 | `npm --prefix web run build` | **通过**（`tsc -b && vite build`，耗时 `2.59s`；入口 JS `61.12 kB` / gzip `19.54 kB`，入口 CSS `190.09 kB` / gzip `31.32 kB`，三个首屏 vendor chunk 哈希未变） |
| 通知纯工具函数边界校验 | `node --experimental-strip-types`（路由映射、角标 `0/1/99/100`、类型标签与相对时间） | **12 / 12 通过** |
| Codex 独立只读二审（三轮） | Codex `gpt-6.2-astra` (`high`) 静态源码核查 + 实际 React Provider / Hook 内存模拟 | 确认访客零请求、双查询隔离、并发读空自动补拉（恰好补发 1 次 GET，无重复）、4 种跨账号/401 写阻断（0 次 POST）；最后两项前端状态边界（`useNotificationList` 随 `sessionVersion` 重载、过渡失败清理残留 `null`）已修复并重新构建通过 |
| 后端零改动与空白检查 | `git diff --stat -- server/ processing/` + `git diff --check` | **0 行后端改动、0 空白告警** |
| OpenSpec 严格校验 | `openspec validate --all --strict --no-interactive` | **通过** |

---

## 2. 已交付能力与边界验证

1. **后端接口契约零侵入对接**：
   - 完整对接 Wave 3-B 既有四个接口：`GET /api/v1/me/notifications`（桌面铃铛 `unreadOnly=false, limit=10`；个人空间 `unreadOnly=false|true, limit=100`）、`GET /api/v1/me/notifications/unread-count`、`POST /api/v1/me/notifications/{id}/read`（`204` / 失权 `404`）与 `POST /api/v1/me/notifications/read-all`；写操作复用 `web/src/api.ts` 自动携带 `X-XSRF-TOKEN` 与同源 Cookie。
2. **访客零请求与跨标签页会话隔离**：
   - 未登录访客（`me === null`）不渲染通知入口、不发起任何通知请求、不注册轮询定时器；
   - `web/src/auth.tsx` 通过 `localStorage` `storage` 事件与 `BroadcastChannel` 跨标签页广播登录/退出过渡与最终账号状态（并在失败时回查覆盖过渡标记），`NotificationProvider` 写前通过实时 `/api/v1/auth/me` 核对 Cookie 归属并在重查确认同账号时经 `sessionVersion` 自动恢复列表与会话，且不重挂根路由子树。
3. **双视图隔离与边界一致性**：
   - 按 `(unreadOnly, limit)` 分别缓存桌面铃铛浮层与个人空间通知页，互不覆盖；
   - 单条已读立即更新行状态（`404` 失权条目直接移除），未读角标以服务端 `/unread-count` 校准为准；「仅未读」当前页读空且服务端未读数仍 `> 0` 时在 React 提交后自动补拉下一页，避免误显空态。
4. **桌面 / 移动端与无障碍**：
   - 桌面液态玻璃顶栏铃铛浮层支持 `Escape` 归焦、外部点击与路由变化自动关闭，明暗双主题对比度经核算分别约 `4.97:1`（亮色）与 `4.54:1`（暗色）；
   - 移动端顶栏（`≤767px`）与悬浮抽屉同步提供未读角标入口，新增 `/notifications` 路由经 `RequireAuth` 跳转 `/me?tab=notifications`。

---

## 3. 已知限制

- **纯前端跨标签页毫秒级 Cookie 切换 TOCTOU 窗口**：在「写前 `GET /api/v1/auth/me` 返回账号 A」到「紧接着发出的 `POST /api/v1/me/notifications/read-all` 抵达服务端」之间的毫秒级间隔内，若另一标签页恰好完成登录 B 改写浏览器 Cookie，服务端仅凭当前 Cookie 识别身份（与全站所有 `/api/v1/me/**` Cookie 写接口一致）。本变更严格遵循后端零改动范围，未新增自定义预期账号请求头；若未来需消除全站该类毫秒级窗口，应在后端统一为会话写接口设计预期账号校验机制。
- 本轮验证基于生产构建、纯函数测试与 React Provider/Hook 内存模拟，尚未在运行态后端实例上执行真实双标签页浏览器 E2E 视觉验收。
