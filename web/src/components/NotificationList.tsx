import { Link } from 'react-router-dom'
import { formatNotificationTime, notificationKindMeta, notificationTargetLink } from '../lib/notifications'
import { useNotifications, type useNotificationList } from '../notifications'
import { CheckCheckIcon } from './Icons'

export function MarkAllNotificationsButton() {
  const { unreadCount, markAllRead, pending, markingAll } = useNotifications()
  return (
    <button type="button" className="notif-action"
            disabled={!unreadCount || pending.size > 0} onClick={() => void markAllRead()}>
      <CheckCheckIcon size={15} />
      {markingAll ? '标记中…' : '全部已读'}
    </button>
  )
}

export default function NotificationList({
  list, reload, unreadOnly = false, showReadAction = false, onFollow,
}: ReturnType<typeof useNotificationList> & {
  unreadOnly?: boolean
  showReadAction?: boolean
  onFollow?: () => void
}) {
  const { markRead, pending, markingAll } = useNotifications()
  return (
    <div aria-busy={!list || list.loading}>
      {list?.error && (
        <div className="notif-status">
          <span role="alert">{list.error}</span>
          <button type="button" className="notif-action" onClick={() => void reload()}>重试</button>
        </div>
      )}
      {(!list || list.loading) && <p className="notif-status" role="status">加载通知…</p>}
      {list && !list.loading && !list.error && !list.items.length && (
        <p className="notif-status">{unreadOnly ? '没有未读通知' : '暂无追更通知'}</p>
      )}
      {!!list?.items.length && (
        <ul className="notif-list">
          {list.items.map(item => {
            const unread = item.readAt === null
            const kind = notificationKindMeta(item.kind)
            return (
              <li key={item.id} className={`notif-item${unread ? ' is-unread' : ''}`}>
                <Link to={notificationTargetLink(item)} className="notif-item-link"
                      onClick={() => {
                        if (unread) void markRead(item.id)
                        onFollow?.()
                      }}>
                  <span className="notif-item-meta">
                    {unread && <span className="notif-unread-dot" role="img" aria-label="未读" />}
                    <span className={`notif-kind is-${kind.tone}`}>{kind.label}</span>
                    <time dateTime={item.createdAt}>{formatNotificationTime(item.createdAt)}</time>
                  </span>
                  <strong>{item.title}</strong>
                  {item.summary && <span className="notif-summary">{item.summary}</span>}
                </Link>
                {showReadAction && unread && (
                  <button type="button" className="notif-action"
                          aria-label={`将「${item.title}」标为已读`}
                          disabled={markingAll || pending.has(item.id)} onClick={() => void markRead(item.id)}>
                    {pending.has(item.id) ? '标记中…' : '标为已读'}
                  </button>
                )}
              </li>
            )
          })}
        </ul>
      )}
    </div>
  )
}
