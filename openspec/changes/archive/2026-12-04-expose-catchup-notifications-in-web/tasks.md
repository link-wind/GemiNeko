## 1. 共享通知工具与状态上下文

- [x] 1.1 新建 `web/src/lib/notifications.ts`（类型定义、`notificationTargetLink`、`notificationKindMeta`、`formatUnreadBadge`、`formatNotificationTime`）
- [x] 1.2 新建 `web/src/notifications.tsx`（`NotificationProvider` + `useNotifications`，实现访客零请求、用户切换重置与并发防串号、可见页签节流刷新、列表拉取、`markRead` 含 404 失权清理及 `markAllRead`）

## 2. 顶栏通知浮层、移动端入口与个人空间通知中心

- [x] 2.1 在 `web/src/components/Icons.tsx` 导出 `BellIcon`、`CheckCheckIcon`，新建 `web/src/components/NotificationBell.tsx` 并接入 `UserPopover.tsx` 顶栏操作区
- [x] 2.2 在 `web/src/App.tsx` 挂载 `NotificationProvider`、新增 `/notifications` 重定向路由、补齐移动端顶栏与抽屉菜单通知入口
- [x] 2.3 在 `web/src/pages/Me.tsx` 扩展 `notifications` 页签（全部/仅未读切换、单条已读、全部已读、刷新、点击跳转目标页、空态与错误重试）
- [x] 2.4 在 `web/src/styles/layout.css`、`pages.css`、`responsive.css` 补齐明暗双主题与移动端样式

## 3. 二审、构建验证与归档

- [x] 3.1 跑通 `npm --prefix web run build` 与工具函数校验，委派 Codex（`gpt-6.2-astra` / `high`）执行独立只读二审并修复全部问题
- [x] 3.2 产出 `docs/validation/expose-catchup-notifications-in-web.md`，跑通 `openspec validate --all --strict --no-interactive` 并归档提交
