# Design: Web 前端接入站内追更通知中心

## 1. 后端接口契约（现状只读消费，零后端变更）

依据 `NotificationController.java` / `NotificationService.java` / `NotificationRepository.java`：

- `GET /api/v1/me/notifications?unreadOnly={boolean}&limit={1..100}`
  - 响应：`{ unreadCount: number, items: NotificationItem[] }`
  - `NotificationItem` 字段：`id`、`kind`（`CATALOG_EPISODE_UPDATED` | `WORK_CHAPTER_PUBLISHED` | `WORK_PUBLISHED`）、`targetType`（`ANIME_CATALOG` | `WORK`）、`targetId`、`title`、`summary`、`readAt`（ISO 字符串或 `null`）、`createdAt`（ISO 字符串）
- `GET /api/v1/me/notifications/unread-count` → `{ unreadCount: number }`
- `POST /api/v1/me/notifications/{id}/read` → `204 No Content`（不存在或已失权时返回 `404 NOTIFICATION_NOT_FOUND`）
- `POST /api/v1/me/notifications/read-all` → `{ marked: number }`
- 所有写操作经既有 `web/src/api.ts` 自动携带 `X-XSRF-TOKEN` 头与同源 Cookie。

## 2. 状态与数据流设计（`web/src/notifications.tsx`）

1. **单一事实源 `NotificationProvider` / `useNotifications()`**：
   - 挂载于 `App.tsx`（`ToastProvider` 内部），订阅 `useAuth().me`；通过内部 `useLayoutEffect` 随 `me?.id` 重置通知状态，不通过 `key` 重挂 `{children}` 路由子树；
   - **访客零请求与跨标签页账号隔离**：`me === null` 时立即清空本地状态并禁用一切请求与定时器；`auth.tsx` 在登录/退出/账号变更时经 `localStorage` `storage` 事件与 `BroadcastChannel` 跨标签页广播会话变更，其他标签页收到后立即清空旧会话并重查 `/api/v1/auth/me`，同时通知读写前同步核对广播账号 ID，杜绝旧标签页以 A 界面读写 B 的通知；
   - **轻量未读轮询与聚焦刷新**：登录后拉取一次 `/unread-count`；监听 `window` `focus` 与 `document` `visibilitychange`（节流间隔 ≥ 15 秒），并在页面可见时每 60 秒低频刷新未读数；后台静默轮询失败不弹 Toast 骚扰用户，显式用户交互（打开浮层、进入通知页、标为已读、全部已读）失败则明确呈现错误与重试入口。
2. **列表加载与写操作同步**：
   - `loadNotifications({ unreadOnly, limit })` 按 `(unreadOnly, limit)` 独立缓存列表并同步回填服务端返回的精确 `unreadCount`（服务端已使用 `REPEATABLE READ` 同快照保证一致性）；
   - `markRead(id)`：对未读项请求 `POST /api/v1/me/notifications/${id}/read`；成功后立即更新该行 `readAt`（不盲目本地 `count - 1`，以服务端 `/unread-count` 校准为准）；若「仅未读」缓存页因此读空且服务端未读数仍大于 0，自动补拉下一页避免误显空态；若服务端返回 `404`（目标作品刚撤回/转私有导致通知不可见），从本地列表移除该条并重新校准未读数，不卡死界面；
   - `markAllRead()`：请求 `POST /api/v1/me/notifications/read-all`，成功后将当前列表全部置为已读、`unreadCount` 归零，并通过 Toast 反馈结果；并发点击期间加按钮防重状态。
3. **纯函数工具（`web/src/lib/notifications.ts`）**：
   - `notificationTargetLink(item)`：`ANIME_CATALOG` → `/catalog/${item.targetId}`，`WORK` → `/works/${item.targetId}`，未知类型安全回退 `/me?tab=notifications`；
   - `notificationKindMeta(kind)`：输出中文标签（`番剧更新` / `章节发布` / `作品发布` / `站内通知`）与视觉色调；
   - `formatUnreadBadge(count)`：`0` 返回空，`1..99` 返回原数字，`> 99` 返回 `'99+'`；
   - `formatNotificationTime(iso)`：与 `Me.tsx` 一致的相对时间（刚刚 / N 分钟前 / N 小时前 / 昨天 HH:mm / MM-DD HH:mm）。

## 3. UI 与交互设计

1. **图标扩展（`web/src/components/Icons.tsx`）**：从 `lucide-react` 导出 `BellIcon`、`CheckCheckIcon`。
2. **桌面顶栏通知浮层（`web/src/components/NotificationBell.tsx`）**：
   - 渲染于 `UserPopover.tsx` 的 `.nav-actions` 中（仅 `me` 存在时显示），位于书架/历史图标旁；
   - 按钮复用 `.nav-icon-btn nav-quick-btn`，有未读时叠加高对比度胶囊/数字角标（`.nav-icon-badge`），具完整 `aria-label` / `aria-haspopup="dialog"` / `aria-expanded`；
   - 浮层复用 `.user-popover` 同源液态玻璃样式（`.notif-popover`），支持 `Escape` / 外部点击 / 路由变更自动关闭；
   - 浮层展示最近 10 条通知，顶部提供「全部已读」与「查看全部 ›（`/me?tab=notifications`）」，点击单条通知若未读则自动标记已读并跳转目标页（不阻塞导航）。
3. **移动端适配（`web/src/App.tsx` + `web/src/styles/responsive.css`）**：
   - `≤ 767px` 顶栏在搜索图标旁为登录用户展示便携铃铛直达按钮（指向 `/me?tab=notifications` 并带未读角标）；
   - `.nav-mobile-menu` 内新增「追更通知」菜单项并展示未读数字角标。
4. **个人空间通知中心（`web/src/pages/Me.tsx` + `web/src/App.tsx`）**：
   - `MainTab` 扩展为 `'continue' | 'favorites' | 'completed' | 'history' | 'notifications'`；`App.tsx` 新增 `<Route path="/notifications" element={<RequireAuth><Navigate to="/me?tab=notifications" replace /></RequireAuth>} />`；
   - `Me.tsx` 的 `SegmentedTabs` 增加「追更通知」页签（携带未读数/红点），切换到该页签时渲染完整通知面板（`全部` / `仅未读` 筛选、`刷新`、`全部已读`、逐条未读高亮卡片、单条「标为已读」按钮、点击标题/卡片直达内容并自动标为已读、空态与错误重试态），且保留动画/漫画空间既有逻辑不受破坏。

## 4. 验证策略

1. Node 内置断言或类型编译检查纯工具函数（链接映射、角标格式化、类型标签）边界行为；
2. `npm --prefix web run build`（`tsc -b && vite build`）全量通过，确认首屏主包体积无异常膨胀；
3. 委派 Codex（`gpt-6.2-astra` / `high`）执行独立只读二审，核查访客零请求、CSRF、404 失权降级、竞态取消、明暗主题对比度与移动端布局；
4. `openspec validate --all --strict --no-interactive` 全绿并记录 `docs/validation/expose-catchup-notifications-in-web.md`。

## 5. 2026-12-04 实现、三轮 Codex 独立只读二审与实测结果

- **实现与三轮 Codex（`gpt-6.2-astra` / `high`）独立只读审查闭环**：
  - 首轮实现由 Codex（`gpt-6.2-sol` / `medium`）完成；
  - 第一轮二审指出 2 Major + 3 Minor：补齐 `specs/web-ui/spec.md` 规格增量、`auth.tsx` 跨标签页广播与会话立即失效、移除重挂路由子树的 `key={me?.id}`、单条已读改以服务端 `/unread-count` 校准、未读页读空后自动补拉下一页；
  - 第二轮复核（含内存 React Provider/Hook 模拟）指出无 `localStorage` 写窗口、同账号重查未重建通知会话与并发已读后 `listsRef` 先于渲染提交的补拉竞态；已补充写前实时 `/api/v1/auth/me` 校验、`auth.tsx` `sessionVersion` 递增以及 `unreadRefillReady` post-commit `useEffect`；
  - 第三轮复核确认并发已读自动补拉与 4 种无存储跨账号/401 写阻断（0 次 POST）均通过，并补齐最后两项前端状态修复（`useNotificationList` 随 `sessionVersion` 自动重载且刷新按钮不再在空列表时误禁用；`logout`/`login` 过渡广播失败后立即回查覆盖残留 `null`）。
- **实测结果**：
  - `npm --prefix web run build`：通过（`2.59s`，入口 JS `61.12 kB` / gzip `19.54 kB`，入口 CSS gzip `31.32 kB`，三个首屏 vendor chunk 哈希无变化）；
  - Node 纯函数断言：12/12 通过；`git diff --check`：0 告警；`server/` 与 `processing/` 0 行改动。
