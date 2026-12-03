import { createContext, useCallback, useContext, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { ApiError, api } from './api'
import { readSyncedAuthUserId, useAuth, type Me } from './auth'
import { useToast } from './components/Toast'
import type { NotificationItem, NotificationPage } from './lib/notifications'

const ENDPOINT = '/api/v1/me/notifications'
const READ_ALL = 'all'

interface ListQuery {
  unreadOnly: boolean
  limit: number
}

interface ListState {
  unreadOnly: boolean
  limit: number
  items: NotificationItem[]
  loading: boolean
  error?: string
}

interface Notifications {
  unreadCount: number
  lists: Record<string, ListState>
  loadNotifications: (query: ListQuery) => Promise<void>
  markRead: (id: string) => Promise<void>
  markAllRead: () => Promise<void>
  pending: ReadonlySet<string>
  markingAll: boolean
}

interface Session {
  userId: string
  revision: number
  requestNumber: number
  appliedCount: number
  loadingLists: Set<string>
  writes: Map<string, Promise<unknown>>
  needsCountRefresh: boolean
  needsUnreadRefill: boolean
  unreadRefillReady: boolean
}

function newSession(userId: string): Session {
  return {
    userId,
    revision: 0,
    requestNumber: 0,
    appliedCount: 0,
    loadingLists: new Set(),
    writes: new Map(),
    needsCountRefresh: false,
    needsUnreadRefill: false,
    unreadRefillReady: false,
  }
}

const NotificationContext = createContext<Notifications>({
  unreadCount: 0,
  lists: {},
  loadNotifications: async () => {},
  markRead: async () => {},
  markAllRead: async () => {},
  pending: new Set(),
  markingAll: false,
})

export function NotificationProvider({ children }: { children: ReactNode }) {
  const { me, sessionVersion, refresh: refreshAuth } = useAuth()
  const { showToast } = useToast()
  const userId = me?.id ?? null

  const [unreadCount, setUnreadCount] = useState(0)
  const [lists, setLists] = useState<Notifications['lists']>({})
  const [pending, setPending] = useState<ReadonlySet<string>>(new Set())
  const [refillTick, setRefillTick] = useState(0)
  const sessionRef = useRef<Session | null>(null)

  // 仅重置通知内部状态与会话令牌，避免通过 key 重挂 children 导致路由与页面子树状态丢失；
  // 依赖 sessionVersion 确保即便重查后仍是同一 userId，也能从失效/401 状态恢复新建会话。
  useLayoutEffect(() => {
    sessionRef.current = userId ? newSession(userId) : null
    setUnreadCount(0)
    setLists({})
    setPending(new Set())
    return () => {
      sessionRef.current = null
    }
  }, [userId, sessionVersion])

  const invalidateSession = useCallback((notifySwitch = false) => {
    sessionRef.current = null
    setUnreadCount(0)
    setLists({})
    setPending(new Set())
    if (notifySwitch) {
      showToast('登录状态已变更，正在同步当前账号', 'info')
    }
    void refreshAuth()
  }, [refreshAuth, showToast])

  const ensureSessionMatchesSyncedUser = useCallback((session: Session | null): session is Session => {
    if (!session) return false
    const syncedUserId = readSyncedAuthUserId()
    if (syncedUserId !== undefined && syncedUserId !== session.userId) {
      invalidateSession(false)
      return false
    }
    return true
  }, [invalidateSession])

  /**
   * 通过实时 /api/v1/auth/me 确认浏览器当前 Cookie 归属与本地会话一致；
   * 即使 localStorage / BroadcastChannel 不可用或广播尚未抵达，也能阻断跨账号写操作。
   */
  const verifyLiveSessionIdentity = useCallback(async (session: Session, notifyOnMismatch: boolean): Promise<boolean> => {
    if (!ensureSessionMatchesSyncedUser(session)) return false
    try {
      const liveMe = await api.get<Me>('/api/v1/auth/me')
      if (sessionRef.current !== session) return false
      if (liveMe.id !== session.userId) {
        invalidateSession(notifyOnMismatch)
        return false
      }
      return true
    } catch (error) {
      if (sessionRef.current !== session) return false
      if (error instanceof ApiError && error.status === 401) {
        invalidateSession(notifyOnMismatch)
        return false
      }
      throw error
    }
  }, [ensureSessionMatchesSyncedUser, invalidateSession])

  const applyCount = useCallback((session: Session, requestNumber: number, count: number) => {
    if (requestNumber < session.appliedCount) return
    session.appliedCount = requestNumber
    setUnreadCount(count)
  }, [])

  const loadNotifications = useCallback(async ({ unreadOnly, limit }: ListQuery) => {
    const session = sessionRef.current
    if (!ensureSessionMatchesSyncedUser(session)) return
    const key = listKey(unreadOnly, limit)
    if (session.loadingLists.has(key)) return
    session.loadingLists.add(key)
    setLists(prev => ({
      ...prev,
      [key]: { unreadOnly, limit, items: prev[key]?.items ?? [], loading: true },
    }))

    try {
      while (sessionRef.current === session) {
        if (session.writes.size) {
          await Promise.allSettled(session.writes.values())
          continue
        }
        if (readSyncedAuthUserId() === undefined) {
          if (!(await verifyLiveSessionIdentity(session, false))) return
        } else if (!ensureSessionMatchesSyncedUser(session)) {
          return
        }
        const { revision } = session
        const requestNumber = ++session.requestNumber
        const page = await api.get<NotificationPage>(`${ENDPOINT}?unreadOnly=${unreadOnly}&limit=${limit}`)
        if (sessionRef.current !== session || !ensureSessionMatchesSyncedUser(session)) return
        // 写入前发出的快照可能包含已读项，待写入结束后重新取列表。
        if (session.revision !== revision) continue
        applyCount(session, requestNumber, page.unreadCount)
        setLists(prev => ({ ...prev, [key]: { unreadOnly, limit, items: page.items, loading: false } }))
        return
      }
    } catch (error) {
      if (sessionRef.current === session) {
        if (error instanceof ApiError && error.status === 401) {
          invalidateSession(false)
          return
        }
        setLists(prev => ({
          ...prev,
          [key]: { ...(prev[key] ?? { unreadOnly, limit, items: [] }), loading: false, error: '通知加载失败' },
        }))
      }
    } finally {
      session.loadingLists.delete(key)
    }
  }, [applyCount, ensureSessionMatchesSyncedUser, invalidateSession, verifyLiveSessionIdentity])

  const refreshCount = useCallback(async (reportError = false) => {
    const session = sessionRef.current
    if (!ensureSessionMatchesSyncedUser(session) || session.writes.size) return
    const { revision } = session
    const requestNumber = ++session.requestNumber
    const current = () => sessionRef.current === session && session.revision === revision
    try {
      if (readSyncedAuthUserId() === undefined) {
        if (!(await verifyLiveSessionIdentity(session, false))) return
      }
      const result = await api.get<{ unreadCount: number }>(`${ENDPOINT}/unread-count`)
      if (!current() || !ensureSessionMatchesSyncedUser(session)) return
      applyCount(session, requestNumber, result.unreadCount)
      if (session.needsUnreadRefill) {
        session.unreadRefillReady = true
        setRefillTick(t => t + 1)
      }
    } catch (error) {
      if (error instanceof ApiError && error.status === 401 && sessionRef.current === session) {
        invalidateSession(false)
        return
      }
      if (reportError && current()) {
        showToast('刷新未读数失败', 'error', {
          label: '重试',
          onClick: () => { if (sessionRef.current === session) void refreshCount(true) },
        })
      }
    }
  }, [applyCount, ensureSessionMatchesSyncedUser, invalidateSession, showToast, verifyLiveSessionIdentity])

  // 在 React 提交行移除与服务端校准后的未读总数之后，再核对是否需要补拉「仅未读」下一页，避免先于渲染提交读取旧列表。
  useEffect(() => {
    const session = sessionRef.current
    if (!session || !session.needsUnreadRefill || !session.unreadRefillReady || session.writes.size > 0 || pending.size > 0) {
      return
    }
    session.needsUnreadRefill = false
    session.unreadRefillReady = false
    if (unreadCount <= 0) return
    for (const list of Object.values(lists)) {
      if (list.unreadOnly && !list.loading && !list.error && list.items.length === 0) {
        void loadNotifications({ unreadOnly: true, limit: list.limit })
      }
    }
  }, [refillTick, lists, unreadCount, pending.size, userId, sessionVersion, loadNotifications])

  useEffect(() => {
    if (!userId) return
    let active = true
    let lastRefresh = 0
    let timer: number | undefined

    function refreshVisible() {
      if (document.visibilityState !== 'visible' || Date.now() - lastRefresh < 15_000) return
      lastRefresh = Date.now()
      void refreshCount()
    }
    function syncVisibility() {
      window.clearInterval(timer)
      if (document.visibilityState !== 'visible') return
      refreshVisible()
      timer = window.setInterval(refreshVisible, 60_000)
    }

    // 跳过 StrictMode 在开发环境立即清理的首次 effect。
    queueMicrotask(() => {
      if (!active) return
      lastRefresh = Date.now()
      void refreshCount()
      syncVisibility()
    })
    window.addEventListener('focus', refreshVisible)
    document.addEventListener('visibilitychange', syncVisibility)
    return () => {
      active = false
      window.clearInterval(timer)
      window.removeEventListener('focus', refreshVisible)
      document.removeEventListener('visibilitychange', syncVisibility)
    }
  }, [userId, sessionVersion, refreshCount])

  const writeRead = useCallback(async (id: string) => {
    const session = sessionRef.current
    if (!ensureSessionMatchesSyncedUser(session)) return
    const all = id === READ_ALL
    if (session.writes.has(id) || session.writes.has(READ_ALL) || (all && session.writes.size)) return

    session.revision++
    const path = all ? 'read-all' : `${encodeURIComponent(id)}/read`
    const runWrite = (async () => {
      // 写操作前必须实时核对当前浏览器 Cookie 所属账号，无法确认身份则阻止发送写请求。
      const verified = await verifyLiveSessionIdentity(session, true)
      if (!verified || sessionRef.current !== session) {
        return { aborted: true as const }
      }
      const data = await api.post<{ marked: number } | undefined>(`${ENDPOINT}/${path}`)
      return { aborted: false as const, data }
    })()

    session.writes.set(id, runWrite)
    setPending(new Set(session.writes.keys()))
    try {
      const outcome = await runWrite
      if (outcome.aborted || sessionRef.current !== session) return
      const readAt = new Date().toISOString()
      setLists(prev => updateLists(prev, id, readAt))
      if (all) {
        setUnreadCount(0)
        session.needsUnreadRefill = false
        session.unreadRefillReady = false
        showToast(`已将 ${outcome.data?.marked ?? 0} 条通知标为已读`, 'success')
      } else {
        // 单条 204 不无条件本地减一（跨标签页可能已读过），行状态立即更新，未读总数以服务端校准为准。
        session.needsCountRefresh = true
        session.needsUnreadRefill = true
        session.unreadRefillReady = false
      }
    } catch (error) {
      if (sessionRef.current !== session) return
      if (error instanceof ApiError && error.status === 401) {
        invalidateSession(true)
        return
      }
      if (!all && error instanceof ApiError && error.status === 404) {
        setLists(prev => updateLists(prev, id, null))
        session.needsCountRefresh = true
        session.needsUnreadRefill = true
        session.unreadRefillReady = false
      } else {
        showToast(all ? '全部标为已读失败' : '标为已读失败', 'error', {
          label: '重试',
          onClick: () => { if (sessionRef.current === session) void writeRead(id) },
        })
      }
    } finally {
      session.writes.delete(id)
      if (sessionRef.current === session) {
        setPending(new Set(session.writes.keys()))
        if (!session.writes.size) {
          const reportError = session.needsCountRefresh
          session.needsCountRefresh = false
          void refreshCount(reportError)
        }
      }
    }
  }, [ensureSessionMatchesSyncedUser, invalidateSession, refreshCount, showToast, verifyLiveSessionIdentity])

  const markAllRead = useCallback(() => writeRead(READ_ALL), [writeRead])

  return (
    <NotificationContext.Provider value={{
      unreadCount, lists, loadNotifications, markRead: writeRead, markAllRead, pending, markingAll: pending.has(READ_ALL),
    }}>
      {children}
    </NotificationContext.Provider>
  )
}

function updateLists(lists: Notifications['lists'], id: string, readAt: string | null) {
  return Object.fromEntries(Object.entries(lists).map(([key, list]) => [
    key,
    {
      ...list,
      items: list.items.flatMap(item => {
        if (id !== READ_ALL && item.id !== id) return [item]
        if (list.unreadOnly || readAt === null) return []
        return [item.readAt ? item : { ...item, readAt }]
      }),
    },
  ]))
}

function listKey(unreadOnly: boolean, limit: number) {
  return `${unreadOnly}:${limit}`
}

export function useNotifications() {
  return useContext(NotificationContext)
}

export function useNotificationList(unreadOnly: boolean, limit: number) {
  const { sessionVersion } = useAuth()
  const { lists, loadNotifications } = useNotifications()
  const reload = useCallback(() => loadNotifications({ unreadOnly, limit }), [loadNotifications, unreadOnly, limit])
  useEffect(() => {
    let active = true
    queueMicrotask(() => { if (active) void reload() })
    return () => { active = false }
  }, [reload, sessionVersion])
  return { list: lists[listKey(unreadOnly, limit)], reload }
}
