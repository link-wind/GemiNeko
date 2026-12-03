import { createContext, useCallback, useContext, useEffect, useRef, useState } from 'react'
import { api } from './api'

const AUTH_SYNC_KEY = 'ms-auth-session-sync'
const AUTH_SYNC_CHANNEL = 'ms-auth-session-sync'

export interface Me {
  id: string
  login: string
  role: string
  createdAt?: string | null
  email?: string | null
}

interface AuthState {
  me: Me | null
  loading: boolean
  sessionVersion: number
  refresh: () => Promise<void>
  logout: () => Promise<void>
  notifySessionTransition: () => void
}

interface AuthSyncPayload {
  userId: string | null
  ts: number
  nonce: string
}

function parseSyncPayload(raw: string | null): AuthSyncPayload | null {
  if (!raw) return null
  try {
    const data = JSON.parse(raw) as Partial<AuthSyncPayload>
    if (data.userId !== null && typeof data.userId !== 'string') return null
    return {
      userId: data.userId,
      ts: typeof data.ts === 'number' ? data.ts : 0,
      nonce: typeof data.nonce === 'string' ? data.nonce : '',
    }
  } catch {
    return null
  }
}

/**
 * 读取同源其他标签页最近广播的已确认账号 ID。
 * 返回 `undefined` 表示当前浏览器尚无同步记录或本地存储不可用。
 */
export function readSyncedAuthUserId(): string | null | undefined {
  try {
    const parsed = parseSyncPayload(window.localStorage.getItem(AUTH_SYNC_KEY))
    return parsed ? parsed.userId : undefined
  } catch {
    return undefined
  }
}

function broadcastAuthChange(userId: string | null, channel: BroadcastChannel | null) {
  const payload: AuthSyncPayload = {
    userId,
    ts: Date.now(),
    nonce: Math.random().toString(36).slice(2),
  }
  try {
    window.localStorage.setItem(AUTH_SYNC_KEY, JSON.stringify(payload))
  } catch {
    // 隐私模式或禁用存储时降级依赖 BroadcastChannel 与写前 /auth/me 校验
  }
  try {
    channel?.postMessage(payload)
  } catch {
    // BroadcastChannel 不可用时忽略
  }
}

const AuthContext = createContext<AuthState>({
  me: null,
  loading: true,
  sessionVersion: 0,
  refresh: async () => {},
  logout: async () => {},
  notifySessionTransition: () => {},
})

export function AuthProvider({ children }: { children: React.ReactNode }) {
  const [me, setMe] = useState<Me | null>(null)
  const [loading, setLoading] = useState(true)
  const [sessionVersion, setSessionVersion] = useState(0)
  const meIdRef = useRef<string | null>(null)
  const initializedRef = useRef(false)
  const seqRef = useRef(0)
  const channelRef = useRef<BroadcastChannel | null>(null)

  const notifySessionTransition = useCallback(() => {
    broadcastAuthChange(null, channelRef.current)
  }, [])

  const refreshInternal = useCallback(async (fromSync: boolean) => {
    const seq = ++seqRef.current
    let nextMe: Me | null = null
    try {
      nextMe = await api.get<Me>('/api/v1/auth/me')
    } catch {
      nextMe = null
    }
    if (seq !== seqRef.current) return
    const nextId = nextMe?.id ?? null
    meIdRef.current = nextId
    initializedRef.current = true
    setMe(nextMe)
    setLoading(false)
    setSessionVersion(v => v + 1)
    if (!fromSync && nextId !== readSyncedAuthUserId()) {
      broadcastAuthChange(nextId, channelRef.current)
    }
  }, [])

  const refresh = useCallback(() => refreshInternal(false), [refreshInternal])

  const logout = useCallback(async () => {
    seqRef.current++
    // 先于 Cookie 变更广播过渡信号，让同源其他标签页尽早失效旧会话
    broadcastAuthChange(null, channelRef.current)
    try {
      await api.post('/api/v1/auth/logout')
    } catch (error) {
      // 退出失败时立即以服务端真实身份覆盖过渡信号，防止 localStorage 残留 null 引发重复重查
      void refreshInternal(false)
      throw error
    }
    meIdRef.current = null
    initializedRef.current = true
    setMe(null)
    setLoading(false)
    setSessionVersion(v => v + 1)
    broadcastAuthChange(null, channelRef.current)
  }, [refreshInternal])

  useEffect(() => {
    void refreshInternal(false)
  }, [refreshInternal])

  useEffect(() => {
    let channel: BroadcastChannel | null = null
    if (typeof BroadcastChannel !== 'undefined') {
      try {
        channel = new BroadcastChannel(AUTH_SYNC_CHANNEL)
      } catch {
        channel = null
      }
    }
    channelRef.current = channel

    function handleExternalSync(nextUserId: string | null | undefined) {
      if (nextUserId === undefined) return
      if (nextUserId === meIdRef.current && initializedRef.current) return
      // 立即清空旧账号视图与会话（阻断旧标签页继续读写新账号数据），再向后端重新确认身份。
      meIdRef.current = null
      setMe(null)
      setSessionVersion(v => v + 1)
      void refreshInternal(true)
    }

    function onStorage(e: StorageEvent) {
      if (e.key !== AUTH_SYNC_KEY) return
      handleExternalSync(parseSyncPayload(e.newValue)?.userId)
    }

    function onMessage(e: MessageEvent) {
      const data = e.data as Partial<AuthSyncPayload> | null
      if (!data || (data.userId !== null && typeof data.userId !== 'string')) return
      handleExternalSync(data.userId)
    }

    window.addEventListener('storage', onStorage)
    channel?.addEventListener('message', onMessage)
    return () => {
      window.removeEventListener('storage', onStorage)
      channel?.removeEventListener('message', onMessage)
      channel?.close()
      if (channelRef.current === channel) channelRef.current = null
    }
  }, [refreshInternal])

  return (
    <AuthContext.Provider value={{ me, loading, sessionVersion, refresh, logout, notifySessionTransition }}>
      {children}
    </AuthContext.Provider>
  )
}

export function useAuth() {
  return useContext(AuthContext)
}
