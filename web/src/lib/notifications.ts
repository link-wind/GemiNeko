export interface NotificationItem {
  id: string
  kind: string
  targetType: string
  targetId: string
  title: string
  summary: string | null
  readAt: string | null
  createdAt: string
}

export interface NotificationPage {
  unreadCount: number
  items: NotificationItem[]
}

export const NOTIFICATIONS_LINK = '/me?tab=notifications'

export function notificationTargetLink({ targetType, targetId }: Pick<NotificationItem, 'targetType' | 'targetId'>): string {
  switch (targetType) {
    case 'ANIME_CATALOG': return `/catalog/${encodeURIComponent(targetId)}`
    case 'WORK': return `/works/${encodeURIComponent(targetId)}`
    default: return NOTIFICATIONS_LINK
  }
}

export function notificationKindMeta(kind: string) {
  switch (kind) {
    case 'CATALOG_EPISODE_UPDATED': return { label: '番剧更新', tone: 'cyan' }
    case 'WORK_CHAPTER_PUBLISHED': return { label: '章节发布', tone: 'rose' }
    case 'WORK_PUBLISHED': return { label: '作品发布', tone: 'amber' }
    default: return { label: '站内通知', tone: 'neutral' }
  }
}

export function formatUnreadBadge(count: number): string {
  return count <= 0 ? '' : count > 99 ? '99+' : String(count)
}

export function formatNotificationTime(iso: string, now = new Date()): string {
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return ''
  const minutes = Math.max(0, Math.floor((now.getTime() - date.getTime()) / 60_000))
  if (minutes < 1) return '刚刚'
  if (minutes < 60) return `${minutes} 分钟前`
  if (minutes < 1440) return `${Math.floor(minutes / 60)} 小时前`

  const pad = (n: number) => String(n).padStart(2, '0')
  const time = `${pad(date.getHours())}:${pad(date.getMinutes())}`
  const today = new Date(now.getFullYear(), now.getMonth(), now.getDate())
  const yesterday = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1)
  if (date >= yesterday && date < today) return `昨天 ${time}`
  return `${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${time}`
}
