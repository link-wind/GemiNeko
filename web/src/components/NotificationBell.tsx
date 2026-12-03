import { useEffect, useId, useRef, useState } from 'react'
import { Link, useLocation } from 'react-router-dom'
import { formatUnreadBadge, NOTIFICATIONS_LINK } from '../lib/notifications'
import { useNotificationList, useNotifications } from '../notifications'
import { BellIcon } from './Icons'
import NotificationList, { MarkAllNotificationsButton } from './NotificationList'

export default function NotificationBell() {
  const { unreadCount } = useNotifications()
  const { key } = useLocation()
  const [openedAt, setOpenedAt] = useState<string | null>(null)
  const open = openedAt === key
  const badge = formatUnreadBadge(unreadCount)
  const id = useId()
  const wrapRef = useRef<HTMLDivElement>(null)
  const buttonRef = useRef<HTMLButtonElement>(null)

  useEffect(() => { setOpenedAt(null) }, [key])

  useEffect(() => {
    if (!open) return
    function handleOutside(event: PointerEvent) {
      if (event.target instanceof Node && !wrapRef.current?.contains(event.target)) setOpenedAt(null)
    }
    function handleEscape(event: KeyboardEvent) {
      if (event.key !== 'Escape') return
      setOpenedAt(null)
      buttonRef.current?.focus()
    }
    document.addEventListener('pointerdown', handleOutside)
    document.addEventListener('keydown', handleEscape)
    return () => {
      document.removeEventListener('pointerdown', handleOutside)
      document.removeEventListener('keydown', handleEscape)
    }
  }, [open])

  return (
    <div ref={wrapRef} className="user-menu-wrap">
      <button type="button" className="nav-icon-btn nav-quick-btn" ref={buttonRef}
              aria-label={unreadCount ? `追更通知，${unreadCount} 条未读` : '追更通知'}
              aria-haspopup="dialog" aria-expanded={open} aria-controls={open ? id : undefined}
              onClick={() => setOpenedAt(open ? null : key)}>
        <BellIcon size={16} />
        {badge && <span className="nav-icon-badge" aria-hidden="true">{badge}</span>}
      </button>
      {open && <NotificationPopover id={id} close={() => setOpenedAt(null)} />}
    </div>
  )
}

function NotificationPopover({ id, close }: { id: string; close: () => void }) {
  const { list, reload } = useNotificationList(false, 10)
  const headingRef = useRef<HTMLHeadingElement>(null)

  useEffect(() => { headingRef.current?.focus() }, [])

  return (
    <div id={id} className="user-popover notif-popover" role="dialog" aria-labelledby={`${id}-title`}>
      <div className="notif-toolbar">
        <h2 id={`${id}-title`} tabIndex={-1} ref={headingRef}>追更通知</h2>
        <MarkAllNotificationsButton />
        <Link className="notif-action" to={NOTIFICATIONS_LINK} onClick={close}>查看全部 ›</Link>
      </div>
      <div className="notif-popover-scroll">
        <NotificationList list={list} reload={reload} onFollow={close} />
      </div>
    </div>
  )
}
