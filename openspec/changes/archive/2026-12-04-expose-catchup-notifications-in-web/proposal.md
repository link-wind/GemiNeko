# Proposal: Web 前端接入站内追更通知中心

## Why

Wave 3-B（`event-driven-catchup-notifications`）已在后端交付完整的持久化站内追更通知链路（`V42__user_notifications.sql`、`NotificationEventConsumer` 幂等扇出、以及受权限隔离和 CSRF 保护的 `/api/v1/me/notifications/**` 四个 REST 端点），但 Web 前端目前尚未接入任何通知入口，用户无法在界面查看未读追更提醒或标记已读。

## What Changes

1. 新增共享通知状态管理（`web/src/notifications.tsx`）：仅对已登录用户激活（访客 0 请求），统一维护未读数、通知列表、单条/全部已读操作以及窗口聚焦与可见页签低频刷新，确保顶栏角标、移动端入口与个人空间列表状态实时一致；
2. 顶栏与移动端接入通知入口：
   - 桌面端顶栏新增液态玻璃风格通知铃铛与未读数字角标（`NotificationBell.tsx`），点击展开浮层查看近期追更通知、一键标为已读/全部已读并直达番剧目录或作品详情；
   - 移动端顶栏与悬浮菜单同步展示带未读角标的通知入口；
3. 个人空间（`Me.tsx`）新增「追更通知」视图（`/me?tab=notifications`，并兼容 `/notifications` 路由重定向），支持「全部 / 仅未读」切换、单条标为已读、全部标为已读、刷新及直达目标内容；
4. 保持后端零改动、完全遵循既有液态玻璃视觉体系与明暗双主题，经 Codex 实现与独立只读二审后通过前端构建及 OpenSpec 严格校验。

## Impact

- 仅修改 `web/` 前端代码与文档，不改动后端接口、数据库表结构或现有路由契约；
- 访客访问公开页面不会产生任何 `/api/v1/me/notifications` 请求或 401 报错提示。
