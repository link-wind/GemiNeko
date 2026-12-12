import {
  AlertTriangle, ArrowDownUp, Bookmark, CheckCircle2, ExternalLink, Film,
  RefreshCw, Server, ShieldCheck, Sparkles,
} from 'lucide-react'
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import {
  api,
  ApiError,
  cinemaApi,
  type CinemaPlayEpisode,
  type CinemaPlayLine,
  type CinemaProgressSnapshot,
  type CinemaSearchHit,
  type CinemaVodDetail,
} from '../api'
import { useAuth } from '../auth'
import CoverImage from '../components/CoverImage'
import Player from '../components/Player'
import { useToast } from '../components/Toast'
import EmptyState from '../components/ui/EmptyState'
import Switch from '../components/ui/Switch'
import { pageTitle } from '../lib/brand'

const PROGRESS_STORAGE_KEY = 'ms-cinema-progress:v1'
const AD_FILTER_STORAGE_KEY = 'ms-cinema-adfilter'
const MAX_PROGRESS_ENTRIES = 100
const EP_CHUNK_SIZE = 50
const SERVER_SYNC_INTERVAL_MS = 8000

interface LocalProgressEntry {
  key: string
  sourceKey: string
  vodId: string
  title: string
  lineIndex: number
  ordinal: number
  positionMs: number
  updatedAt: number
}

function readLocalProgressMap(): Record<string, LocalProgressEntry> {
  try {
    const raw = localStorage.getItem(PROGRESS_STORAGE_KEY)
    if (!raw) return {}
    const parsed = JSON.parse(raw)
    return parsed && typeof parsed === 'object' ? parsed : {}
  } catch {
    return {}
  }
}

function loadLocalProgress(sourceKey: string, vodId: string): LocalProgressEntry | null {
  const map = readLocalProgressMap()
  const entry = map[`${sourceKey}:${vodId}`]
  if (!entry || typeof entry !== 'object') return null
  return entry
}

function saveLocalProgress(entry: LocalProgressEntry): void {
  try {
    const map = readLocalProgressMap()
    map[entry.key] = entry
    const keys = Object.keys(map)
    if (keys.length > MAX_PROGRESS_ENTRIES) {
      keys
        .sort((a, b) => (map[a]?.updatedAt ?? 0) - (map[b]?.updatedAt ?? 0))
        .slice(0, keys.length - MAX_PROGRESS_ENTRIES)
        .forEach(k => { delete map[k] })
    }
    localStorage.setItem(PROGRESS_STORAGE_KEY, JSON.stringify(map))
  } catch {
    // 无痕或受限环境下忽略本地进度写入
  }
}

/** 影视多源聚合播放页：复用全站 <Player />，支持去广告清单代理、登录态云端收藏/进度同步与无感换源。 */
export default function CinemaPlay() {
  const { me, loading: authLoading } = useAuth()
  const meId = me?.id ?? null
  const { showToast } = useToast()
  const [params, setParams] = useSearchParams()

  const sourceKey = (params.get('source') ?? '').trim()
  const vodId = (params.get('id') ?? '').trim()
  const queryTitle = (params.get('q') ?? '').trim()
  const urlEpParam = (params.get('ep') ?? '').trim()

  const [detail, setDetail] = useState<CinemaVodDetail | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [reloadTick, setReloadTick] = useState(0)

  const [lineIndex, setLineIndex] = useState(0)
  const [epIndex, setEpIndex] = useState(0)
  const [resumeMs, setResumeMs] = useState(0)
  const [playNonce, setPlayNonce] = useState(0)
  const [fatalError, setFatalError] = useState(false)

  // HLS 去广告清单代理开关（默认开启；代理失败时自动回退一次直连）
  const [adFilter, setAdFilter] = useState(() => {
    try { return localStorage.getItem(AD_FILTER_STORAGE_KEY) !== 'off' } catch { return true }
  })
  const [proxyFallbackDirect, setProxyFallbackDirect] = useState(false)

  // 云端收藏状态（仅登录态加载）
  const [favStatus, setFavStatus] = useState<'none' | 'WATCHING' | 'COMPLETED'>('none')
  const [favBusy, setFavBusy] = useState(false)

  const [widescreen, setWidescreen] = useState(false)
  const [lightsOff, setLightsOff] = useState(false)
  const [reverseOrder, setReverseOrder] = useState(false)
  const [autoNext, setAutoNext] = useState(() => {
    try { return localStorage.getItem('ms-autoplay') !== 'off' } catch { return true }
  })
  const [chunkIndex, setChunkIndex] = useState(0)

  // 同片多源聚合候选列表（StrictMode 安全，无静态锁死）
  const [siblings, setSiblings] = useState<CinemaSearchHit[]>([])
  const [siblingsLoading, setSiblingsLoading] = useState(false)
  const [siblingsError, setSiblingsError] = useState('')
  const [siblingsTick, setSiblingsTick] = useState(0)

  // 切源保留的集序与播放位置；实时播放进度、服务端版本号与当前激活集标识
  const pendingSwitchRef = useRef<{ ordinal: number; resumeMs: number } | null>(null)
  const currentPosMsRef = useRef(0)
  const currentDurMsRef = useRef<number | null>(null)
  const activePlayKeyRef = useRef('')
  const detailSeqRef = useRef(0)
  const siblingSeqRef = useRef(0)
  const serverVersionRef = useRef(0)
  const serverProgressKeyRef = useRef('')
  const lastServerSyncAtRef = useRef(0)
  const syncInFlightRef = useRef(false)
  const pendingSyncRef = useRef<{
    itemKey: string
    payload: Omit<import('../api').CinemaProgressSaveInput, 'expectedVersion'>
  } | null>(null)
  const appliedUrlEpRef = useRef('')
  const latestUnmountSnapRef = useRef<{
    detail: CinemaVodDetail
    lineIndex: number
    ep: CinemaPlayEpisode
  } | null>(null)

  // 同步文档标题兜底（缺参/加载态）
  useEffect(() => {
    if (!sourceKey || !vodId) {
      document.title = pageTitle('影视播放')
    } else if (!detail) {
      document.title = pageTitle(queryTitle || '影视播放')
    }
  }, [sourceKey, vodId, detail, queryTitle])

  // 登录态加载当前影视的收藏状态（访客零 /api/v1/me/** 请求）
  useEffect(() => {
    if (authLoading || !meId || !sourceKey || !vodId) {
      if (!authLoading) setFavStatus('none')
      return
    }
    let cancelled = false
    api.get<Array<{
      type: string
      cinemaSourceKey?: string | null
      cinemaVodId?: string | null
      status?: 'WATCHING' | 'COMPLETED'
    }>>('/api/v1/me/favorites?type=cinema')
      .then(list => {
        if (cancelled) return
        const hit = list.find(f => f.cinemaSourceKey === sourceKey && f.cinemaVodId === vodId)
        setFavStatus(hit ? (hit.status === 'COMPLETED' ? 'COMPLETED' : 'WATCHING') : 'none')
      })
      .catch(() => {
        if (!cancelled) setFavStatus('none')
      })
    return () => { cancelled = true }
  }, [authLoading, meId, sourceKey, vodId])

  // 拉取当前片源详情：等待鉴权初始化稳定，避免登录态刷新时双拉取闪断；切源时立刻清空旧 detail
  useEffect(() => {
    if (authLoading) return
    const seq = ++detailSeqRef.current
    if (!sourceKey || !vodId) {
      setDetail(null)
      setLoading(false)
      setError('缺少片源或影片参数，请从影视页选择条目进入。')
      return
    }
    setDetail(null)
    setLoading(true)
    setError('')
    setFatalError(false)
    setProxyFallbackDirect(false)
    serverVersionRef.current = 0
    serverProgressKeyRef.current = `${sourceKey}:${vodId}`
    pendingSyncRef.current = null
    appliedUrlEpRef.current = urlEpParam
    lastServerSyncAtRef.current = 0
    currentDurMsRef.current = null

    const progressPromise: Promise<CinemaProgressSnapshot | null> = meId
      ? cinemaApi.getProgressItem(sourceKey, vodId).catch(() => null)
      : Promise.resolve(null)

    Promise.all([cinemaApi.detail(sourceKey, vodId), progressPromise])
      .then(([d, serverSnap]) => {
        if (seq !== detailSeqRef.current) return
        setDetail(d)
        document.title = pageTitle(d.title || queryTitle || '影视播放')

        if (serverSnap) {
          serverVersionRef.current = serverSnap.version
        }

        const pending = pendingSwitchRef.current
        pendingSwitchRef.current = null
        const localSaved = loadLocalProgress(sourceKey, vodId)
        const serverTs = serverSnap?.updatedAt ? Date.parse(serverSnap.updatedAt) : 0
        const preferServer = serverSnap != null
          && (!localSaved || (Number.isFinite(serverTs) && serverTs >= (localSaved.updatedAt ?? 0)))

        const saved = preferServer && serverSnap
          ? {
            lineIndex: serverSnap.lineIndex,
            ordinal: serverSnap.ordinal,
            positionMs: serverSnap.positionMs,
          }
          : localSaved

        const urlEp = Number.parseInt(urlEpParam, 10)
        const savedLineValid = saved != null
          && Number.isInteger(saved.lineIndex)
          && saved.lineIndex >= 0
          && saved.lineIndex < d.playLines.length
        const targetLineIdx = savedLineValid ? saved.lineIndex : 0
        const chosenLine = d.playLines[targetLineIdx] ?? d.playLines[0]
        const eps = chosenLine?.episodes ?? []

        let nextEpIdx = 0
        let nextResume = 0
        if (pending) {
          const byOrd = eps.findIndex(e => e.ordinal === pending.ordinal)
          nextEpIdx = byOrd >= 0 ? byOrd : Math.min(Math.max(0, pending.ordinal - 1), Math.max(0, eps.length - 1))
          nextResume = Math.max(0, pending.resumeMs)
        } else if (Number.isFinite(urlEp) && urlEp > 0 && eps.length > 0) {
          const byOrd = eps.findIndex(e => e.ordinal === urlEp)
          nextEpIdx = byOrd >= 0 ? byOrd : Math.min(urlEp - 1, eps.length - 1)
          if (saved && saved.ordinal === (eps[nextEpIdx]?.ordinal ?? urlEp) && Number.isFinite(saved.positionMs)) {
            nextResume = Math.max(0, saved.positionMs)
          }
        } else if (saved && eps.length > 0) {
          const byOrd = eps.findIndex(e => e.ordinal === saved.ordinal)
          nextEpIdx = byOrd >= 0 ? byOrd : 0
          nextResume = Number.isFinite(saved.positionMs) ? Math.max(0, saved.positionMs) : 0
        }

        setLineIndex(targetLineIdx)
        setEpIndex(nextEpIdx)
        setResumeMs(nextResume)
        currentPosMsRef.current = nextResume
        setChunkIndex(Math.floor(nextEpIdx / EP_CHUNK_SIZE))
      })
      .catch(e => {
        if (seq !== detailSeqRef.current) return
        setDetail(null)
        setError(e instanceof ApiError ? e.message : '加载影片详情失败，请尝试切换其他片源。')
        document.title = pageTitle(queryTitle || '影视播放')
      })
      .finally(() => {
        if (seq === detailSeqRef.current) setLoading(false)
      })

    return () => {
      detailSeqRef.current++
    }
  }, [authLoading, sourceKey, vodId, reloadTick, meId])

  // 仅在 URL ?ep= 实际发生外部变化时同步切集，绝不因 epIndex 变化反向弹回旧集
  useEffect(() => {
    if (!detail || !urlEpParam || urlEpParam === appliedUrlEpRef.current) return
    appliedUrlEpRef.current = urlEpParam
    const targetOrd = Number.parseInt(urlEpParam, 10)
    if (!Number.isFinite(targetOrd) || targetOrd <= 0) return
    const eps = (detail.playLines[lineIndex] ?? detail.playLines[0])?.episodes ?? []
    const byOrd = eps.findIndex(e => e.ordinal === targetOrd)
    if (byOrd >= 0) {
      setEpIndex(byOrd)
      setResumeMs(0)
      currentPosMsRef.current = 0
      setFatalError(false)
      setProxyFallbackDirect(false)
      setChunkIndex(Math.floor(byOrd / EP_CHUNK_SIZE))
    }
  }, [urlEpParam, detail, lineIndex])

  // 并行搜索同名兄弟片源：基于递增序列号，完全兼容 React StrictMode 双挂载并支持失败重试
  const effectiveSearchTitle = (detail?.title || queryTitle).trim()
  useEffect(() => {
    const seq = ++siblingSeqRef.current
    if (!effectiveSearchTitle) {
      setSiblings([])
      setSiblingsLoading(false)
      setSiblingsError('')
      return
    }
    setSiblingsLoading(true)
    setSiblingsError('')
    cinemaApi.search(effectiveSearchTitle)
      .then(res => {
        if (seq !== siblingSeqRef.current) return
        setSiblings(res.items)
      })
      .catch(e => {
        if (seq !== siblingSeqRef.current) return
        setSiblings([])
        setSiblingsError(e instanceof ApiError ? e.message : '备选片源聚合失败')
      })
      .finally(() => {
        if (seq === siblingSeqRef.current) setSiblingsLoading(false)
      })

    return () => {
      siblingSeqRef.current++
    }
  }, [effectiveSearchTitle, siblingsTick])

  const effectiveLineIdx = detail && lineIndex >= 0 && lineIndex < detail.playLines.length ? lineIndex : 0
  const currentLine: CinemaPlayLine | null = detail?.playLines[effectiveLineIdx] ?? null
  const episodes: CinemaPlayEpisode[] = currentLine?.episodes ?? []
  const effectiveEpIdx = epIndex >= 0 && epIndex < episodes.length ? epIndex : 0
  const currentEpisode: CinemaPlayEpisode | null = episodes[effectiveEpIdx] ?? null

  const activePlayKey = detail && currentEpisode
    ? `${detail.sourceKey}:${detail.vodId}:${effectiveLineIdx}:${currentEpisode.ordinal}`
    : ''
  activePlayKeyRef.current = activePlayKey
  latestUnmountSnapRef.current = detail && currentEpisode
    ? { detail, lineIndex: effectiveLineIdx, ep: currentEpisode }
    : null

  const playableDirect = !loading && !error && currentEpisode != null
    && (currentEpisode.kind === 'hls' || currentEpisode.kind === 'mp4')
  const useHlsProxy = playableDirect && currentEpisode.kind === 'hls' && adFilter && !proxyFallbackDirect
  const playerSrc = playableDirect && !fatalError
    ? (useHlsProxy && detail
      ? cinemaApi.hlsPlaylistUrl(detail.sourceKey, detail.vodId, effectiveLineIdx, effectiveEpIdx, true)
      : currentEpisode.url)
    : null
  const playerKind = playableDirect && !fatalError ? (currentEpisode.kind as 'hls' | 'mp4') : null

  const flushServerSyncQueue = useCallback(() => {
    if (!meId || syncInFlightRef.current) return
    const queued = pendingSyncRef.current
    if (!queued) return
    pendingSyncRef.current = null
    if (serverProgressKeyRef.current !== queued.itemKey) return

    syncInFlightRef.current = true
    lastServerSyncAtRef.current = Date.now()
    void cinemaApi.saveProgress({
      ...queued.payload,
      expectedVersion: serverVersionRef.current,
    })
      .then(snap => {
        if (serverProgressKeyRef.current === queued.itemKey) {
          serverVersionRef.current = snap.version
        }
      })
      .catch(err => {
        if (err instanceof ApiError && err.status === 409) {
          const current = err.details?.current as Partial<CinemaProgressSnapshot> | undefined
          if (current && typeof current.version === 'number' && serverProgressKeyRef.current === queued.itemKey) {
            serverVersionRef.current = current.version
          }
        }
      })
      .finally(() => {
        syncInFlightRef.current = false
        if (pendingSyncRef.current) {
          flushServerSyncQueue()
        }
      })
  }, [meId])

  const syncServerProgress = useCallback((
    targetDetail: CinemaVodDetail,
    targetLineIdx: number,
    targetLineName: string | null,
    targetEp: CinemaPlayEpisode,
    posMs: number,
    durMs: number | null,
    force: boolean,
  ) => {
    if (!meId) return
    const itemKey = `${targetDetail.sourceKey}:${targetDetail.vodId}`
    if (serverProgressKeyRef.current !== itemKey) return
    const now = Date.now()
    if (!force && now - lastServerSyncAtRef.current < SERVER_SYNC_INTERVAL_MS) {
      return
    }
    const safePos = Math.max(0, Math.floor(posMs))
    const safeDur = durMs != null && Number.isFinite(durMs) && durMs > 0 ? Math.floor(durMs) : null
    pendingSyncRef.current = {
      itemKey,
      payload: {
        sourceKey: targetDetail.sourceKey,
        vodId: targetDetail.vodId,
        title: targetDetail.title,
        coverUrl: targetDetail.cover || null,
        lineIndex: targetLineIdx,
        lineName: targetLineName,
        ordinal: targetEp.ordinal,
        episodeLabel: targetEp.title,
        positionMs: safePos,
        durationMs: safeDur,
      },
    }
    flushServerSyncQueue()
  }, [meId, flushServerSyncQueue])

  const persistProgressFor = useCallback((
    targetDetail: CinemaVodDetail,
    targetLineIdx: number,
    targetEp: CinemaPlayEpisode,
    posMs: number,
    durMs: number | null = currentDurMsRef.current,
    forceServer = false,
  ) => {
    saveLocalProgress({
      key: `${targetDetail.sourceKey}:${targetDetail.vodId}`,
      sourceKey: targetDetail.sourceKey,
      vodId: targetDetail.vodId,
      title: targetDetail.title,
      lineIndex: targetLineIdx,
      ordinal: targetEp.ordinal,
      positionMs: Math.max(0, Math.floor(posMs)),
      updatedAt: Date.now(),
    })
    const lineName = targetDetail.playLines[targetLineIdx]?.name ?? null
    syncServerProgress(targetDetail, targetLineIdx, lineName, targetEp, posMs, durMs, forceServer)
  }, [syncServerProgress])

  // 页面卸载离开时强制落盘当前进度，避免 8s 节流丢失最后一段进度
  useEffect(() => {
    return () => {
      const snap = latestUnmountSnapRef.current
      if (snap && currentPosMsRef.current > 0) {
        persistProgressFor(snap.detail, snap.lineIndex, snap.ep, currentPosMsRef.current, currentDurMsRef.current, true)
      }
    }
  }, [persistProgressFor])

  // 实时跟踪秒级播放位置（供任意时刻切源 / 暂停 / 刷新精确续播）
  const handleTimeTick = useCallback((sec: number) => {
    if (Number.isFinite(sec) && sec >= 0) {
      currentPosMsRef.current = Math.floor(sec * 1000)
    }
  }, [])

  // 绑定当前播放项快照：旧播放器卸载回调绝不污染新切换集数的 currentPosMsRef，但准确落盘旧集进度
  const handleProgress = useMemo(() => {
    const snapDetail = detail
    const snapLine = lineIndex
    const snapEp = currentEpisode
    const snapKey = activePlayKey
    return (positionMs: number, durationMs: number) => {
      if (!snapDetail || !snapEp || !Number.isFinite(positionMs)) return
      const validDur = Number.isFinite(durationMs) && durationMs > 0 ? Math.floor(durationMs) : null
      if (activePlayKeyRef.current === snapKey) {
        currentPosMsRef.current = Math.max(0, Math.floor(positionMs))
        if (validDur != null) currentDurMsRef.current = validDur
      }
      persistProgressFor(snapDetail, snapLine, snapEp, positionMs, validDur, false)
    }
  }, [detail, lineIndex, currentEpisode, activePlayKey, persistProgressFor])

  function toggleAutoNext(next: boolean) {
    setAutoNext(next)
    try { localStorage.setItem('ms-autoplay', next ? 'on' : 'off') } catch { /* ignore */ }
  }

  function toggleAdFilter(next: boolean) {
    setAdFilter(next)
    setProxyFallbackDirect(false)
    setFatalError(false)
    setResumeMs(currentPosMsRef.current)
    setPlayNonce(n => n + 1)
    try { localStorage.setItem(AD_FILTER_STORAGE_KEY, next ? 'on' : 'off') } catch { /* ignore */ }
    showToast(next ? '已开启 HLS 去广告清单代理' : '已切换为片源原始直连', 'info')
  }

  async function toggleFavorite() {
    if (!detail) return
    if (!me) {
      showToast('登录后即可收藏影视并跨设备同步观看进度。', 'info')
      return
    }
    if (favBusy) return
    setFavBusy(true)
    try {
      if (favStatus === 'none') {
        await cinemaApi.addFavorite(detail.sourceKey, detail.vodId, detail.title, detail.cover)
        setFavStatus('WATCHING')
        showToast(`已收藏「${detail.title}」`, 'success')
      } else {
        await cinemaApi.removeFavorite(detail.sourceKey, detail.vodId)
        setFavStatus('none')
        showToast(`已取消收藏「${detail.title}」`, 'info')
      }
    } catch (e) {
      showToast(e instanceof ApiError ? e.message : '操作收藏失败', 'error')
    } finally {
      setFavBusy(false)
    }
  }

  async function toggleCompleted() {
    if (!detail) return
    if (!me) {
      showToast('登录后即可标记「已看完」并归档至个人空间。', 'info')
      return
    }
    if (favBusy) return
    const nextStatus: 'WATCHING' | 'COMPLETED' = favStatus === 'COMPLETED' ? 'WATCHING' : 'COMPLETED'
    setFavBusy(true)
    try {
      await cinemaApi.setFavoriteStatus(detail.sourceKey, detail.vodId, nextStatus, detail.title, detail.cover)
      setFavStatus(nextStatus)
      showToast(nextStatus === 'COMPLETED' ? `已标记「${detail.title}」为已看完` : `已改回在看「${detail.title}」`, 'success')
    } catch (e) {
      showToast(e instanceof ApiError ? e.message : '更新状态失败', 'error')
    } finally {
      setFavBusy(false)
    }
  }

  const selectEpisode = useCallback((nextIdx: number) => {
    if (nextIdx < 0 || nextIdx >= episodes.length) return
    if (detail && currentEpisode) {
      persistProgressFor(detail, effectiveLineIdx, currentEpisode, currentPosMsRef.current, currentDurMsRef.current, true)
    }
    const nextEp = episodes[nextIdx]
    setEpIndex(nextIdx)
    setResumeMs(0)
    currentPosMsRef.current = 0
    currentDurMsRef.current = null
    setFatalError(false)
    setProxyFallbackDirect(false)
    setChunkIndex(Math.floor(nextIdx / EP_CHUNK_SIZE))
    if (urlEpParam && nextEp) {
      const nextOrdStr = String(nextEp.ordinal)
      appliedUrlEpRef.current = nextOrdStr
      const next = new URLSearchParams(params)
      next.set('ep', nextOrdStr)
      setParams(next, { replace: true })
    }
  }, [episodes, detail, currentEpisode, effectiveLineIdx, persistProgressFor, urlEpParam, params, setParams])

  const selectLine = useCallback((nextLineIdx: number) => {
    if (!detail || nextLineIdx < 0 || nextLineIdx >= detail.playLines.length) return
    const targetEps = detail.playLines[nextLineIdx].episodes
    const curOrdinal = currentEpisode?.ordinal ?? 1
    const aligned = targetEps.findIndex(e => e.ordinal === curOrdinal)
    const nextIdx = aligned >= 0 ? aligned : Math.min(effectiveEpIdx, Math.max(0, targetEps.length - 1))
    const nextEp = targetEps[nextIdx] ?? currentEpisode
    if (nextEp) {
      persistProgressFor(detail, nextLineIdx, nextEp, currentPosMsRef.current, currentDurMsRef.current, true)
    }
    setLineIndex(nextLineIdx)
    setEpIndex(nextIdx)
    setResumeMs(currentPosMsRef.current)
    setFatalError(false)
    setProxyFallbackDirect(false)
    setChunkIndex(Math.floor(nextIdx / EP_CHUNK_SIZE))
  }, [detail, currentEpisode, effectiveEpIdx, persistProgressFor])

  const switchSource = useCallback((hit: CinemaSearchHit) => {
    if (hit.sourceKey === sourceKey && hit.vodId === vodId) return
    if (detail && currentEpisode) {
      persistProgressFor(detail, lineIndex, currentEpisode, currentPosMsRef.current, currentDurMsRef.current, true)
    }
    pendingSwitchRef.current = {
      ordinal: currentEpisode?.ordinal ?? 1,
      resumeMs: currentPosMsRef.current,
    }
    const next = new URLSearchParams()
    next.set('source', hit.sourceKey)
    next.set('id', hit.vodId)
    next.set('q', effectiveSearchTitle || hit.title)
    setParams(next)
    showToast(`正在切换至「${hit.sourceName}」…`, 'info')
  }, [sourceKey, vodId, detail, currentEpisode, lineIndex, persistProgressFor, effectiveSearchTitle, setParams, showToast])

  const nextDirectLineIdx = useMemo(() => {
    if (!detail) return -1
    return detail.playLines.findIndex(
      (l, idx) => idx !== lineIndex && l.episodes.some(e => e.kind === 'hls' || e.kind === 'mp4'),
    )
  }, [detail, lineIndex])

  const nextAlternativeSource = useMemo(() => {
    const others = siblings.filter(s => !(s.sourceKey === sourceKey && s.vodId === vodId))
    return others.find(s => s.hasM3u8) ?? others[0] ?? null
  }, [siblings, sourceKey, vodId])

  const handleFatal = useCallback(() => {
    if (useHlsProxy) {
      setProxyFallbackDirect(true)
      setResumeMs(currentPosMsRef.current)
      setPlayNonce(n => n + 1)
      showToast('去广告清单代理加载失败，已自动回退直连播放…', 'info')
      return
    }
    setFatalError(true)
    showToast('当前片源视频流加载失败，可一键切换其他线路或片源。', 'error')
  }, [useHlsProxy, showToast])

  const handleEnded = useCallback(() => {
    if (autoNext && epIndex + 1 < episodes.length) {
      selectEpisode(epIndex + 1)
    }
  }, [autoNext, epIndex, episodes.length, selectEpisode])

  const chunkCount = Math.max(1, Math.ceil(episodes.length / EP_CHUNK_SIZE))
  const visibleEpisodes = useMemo(() => {
    const start = chunkIndex * EP_CHUNK_SIZE
    const slice = episodes.slice(start, start + EP_CHUNK_SIZE).map((ep, offset) => ({
      ep,
      idx: start + offset,
    }))
    return reverseOrder ? [...slice].reverse() : slice
  }, [episodes, chunkIndex, reverseOrder])

  const playerOverlay = useMemo(() => {
    if (loading) {
      return (
        <div className="cinema-play-overlay" role="status">
          <RefreshCw size={24} className="spin" />
          <div>正在解析片源线路与剧集…</div>
        </div>
      )
    }
    if (error) {
      return (
        <div className="cinema-play-overlay" role="alert">
          <AlertTriangle size={26} />
          <div>{error}</div>
          <div className="cinema-play-overlay-actions">
            <button type="button" className="btn primary mini" onClick={() => setReloadTick(t => t + 1)}>
              重新加载
            </button>
            {nextAlternativeSource && (
              <button type="button" className="btn ghost mini" onClick={() => switchSource(nextAlternativeSource)}>
                切至 {nextAlternativeSource.sourceName}
              </button>
            )}
          </div>
        </div>
      )
    }
    if (detail && (!currentEpisode || detail.playLines.length === 0)) {
      return (
        <div className="cinema-play-overlay" role="status">
          <Film size={26} />
          <div>该片源暂无可播放的剧集地址</div>
          {nextAlternativeSource && (
            <button type="button" className="btn primary mini" onClick={() => switchSource(nextAlternativeSource)}>
              切换至 {nextAlternativeSource.sourceName}
            </button>
          )}
        </div>
      )
    }
    if (currentEpisode && currentEpisode.kind === 'embed') {
      return (
        <div className="cinema-play-overlay" role="status">
          <Sparkles size={26} />
          <div>当前线路为第三方网页播放页（非直连 M3U8/MP4 流）</div>
          <div className="cinema-play-overlay-actions">
            {nextDirectLineIdx >= 0 && (
              <button type="button" className="btn primary mini" onClick={() => selectLine(nextDirectLineIdx)}>
                切至 M3U8 直连线路
              </button>
            )}
            {nextAlternativeSource && (
              <button type="button" className="btn ghost mini" onClick={() => switchSource(nextAlternativeSource)}>
                换源：{nextAlternativeSource.sourceName}
              </button>
            )}
            <a
              href={currentEpisode.url}
              target="_blank"
              rel="noopener noreferrer"
              className="btn ghost mini"
            >
              <ExternalLink size={14} />
              <span>新窗口打开原页</span>
            </a>
          </div>
        </div>
      )
    }
    if (fatalError) {
      return (
        <div className="cinema-play-overlay" role="alert">
          <AlertTriangle size={26} />
          <div>当前视频流加载失败（可能是片源 CDN 失效或跨域受限）</div>
          <div className="cinema-play-overlay-actions">
            <button
              type="button"
              className="btn ghost mini"
              onClick={() => {
                setFatalError(false)
                setPlayNonce(n => n + 1)
              }}
            >
              重试当前线路
            </button>
            {nextDirectLineIdx >= 0 && (
              <button type="button" className="btn primary mini" onClick={() => selectLine(nextDirectLineIdx)}>
                切至下一线路
              </button>
            )}
            {nextAlternativeSource && (
              <button type="button" className="btn primary mini" onClick={() => switchSource(nextAlternativeSource)}>
                切换片源：{nextAlternativeSource.sourceName}
              </button>
            )}
          </div>
        </div>
      )
    }
    return undefined
  }, [
    loading, error, detail, currentEpisode, fatalError,
    nextDirectLineIdx, nextAlternativeSource, selectLine, switchSource,
  ])

  if (!sourceKey || !vodId) {
    return (
      <main className="cinema-play-page">
        <EmptyState
          icon={<Film size={28} />}
          title="缺少影片参数"
          description="请从影视专区选择一部电影或剧集进入播放页。"
          action={<Link to="/cinema" className="btn primary">返回影视空间</Link>}
        />
      </main>
    )
  }

  return (
    <main className="cinema-play-page">
      <nav className="breadcrumb" aria-label="面包屑" style={{ marginBottom: 12 }}>
        <Link to="/cinema">影视空间</Link>
        {effectiveSearchTitle && (
          <>
            <span>/</span>
            <Link to={`/cinema?q=${encodeURIComponent(effectiveSearchTitle)}`}>搜索「{effectiveSearchTitle}」</Link>
          </>
        )}
        <span>/</span>
        <span className="breadcrumb-cur">{detail?.title || queryTitle || '播放中'}</span>
      </nav>

      <div className={'cinema-play-layout' + (widescreen ? ' is-wide' : '')}>
        <div className="cinema-play-main">
          <Player
            key={`${sourceKey}:${vodId}:${lineIndex}:${epIndex}:${useHlsProxy ? 'proxy' : 'direct'}:${playNonce}`}
            src={playerSrc}
            kind={playerKind}
            resumeMs={resumeMs}
            poster={detail?.cover || null}
            overlay={playerOverlay}
            widescreen={widescreen}
            lightsOff={lightsOff}
            onToggleWidescreen={() => setWidescreen(v => !v)}
            onToggleLightsOff={() => setLightsOff(v => !v)}
            onPrev={epIndex > 0 ? () => selectEpisode(epIndex - 1) : null}
            onNext={epIndex + 1 < episodes.length ? () => selectEpisode(epIndex + 1) : null}
            onTimeTick={handleTimeTick}
            onProgress={handleProgress}
            onEnded={handleEnded}
            onFatal={handleFatal}
          />

          {detail && (
            <section className="cinema-panel cinema-meta-card">
              <div className="cinema-meta-poster">
                <CoverImage src={detail.cover} alt={detail.title} />
              </div>
              <div className="cinema-meta-body">
                <div className="row-between" style={{ gap: 10, flexWrap: 'wrap', alignItems: 'flex-start' }}>
                  <h1>
                    {detail.title}
                    {currentEpisode && (
                      <span className="muted" style={{ fontSize: 14, fontWeight: 500, marginLeft: 10 }}>
                        {currentEpisode.title}
                      </span>
                    )}
                  </h1>
                  <div className="row-inline" style={{ gap: 6, flexWrap: 'wrap' }}>
                    <button
                      type="button"
                      className={'btn mini ' + (favStatus !== 'none' ? 'primary' : 'ghost')}
                      disabled={favBusy}
                      onClick={() => void toggleFavorite()}
                    >
                      <Bookmark size={13} />
                      <span>{favStatus !== 'none' ? '已收藏' : '收藏影视'}</span>
                    </button>
                    <button
                      type="button"
                      className={'btn mini ' + (favStatus === 'COMPLETED' ? 'primary' : 'ghost')}
                      disabled={favBusy}
                      onClick={() => void toggleCompleted()}
                    >
                      <CheckCircle2 size={13} />
                      <span>{favStatus === 'COMPLETED' ? '已看完' : '标为已看完'}</span>
                    </button>
                  </div>
                </div>
                <div className="cinema-meta-tags">
                  <span className="cinema-status-pill ok">{detail.sourceName}</span>
                  {currentLine && <span className="cinema-status-pill unknown">{currentLine.name}</span>}
                  {useHlsProxy && (
                    <span className="cinema-status-pill ok" title="仅清洗 .m3u8 广告段，媒体分片直连 CDN">
                      <ShieldCheck size={12} style={{ verticalAlign: -2, marginRight: 3 }} />
                      去广告代理
                    </span>
                  )}
                  {detail.year && <span className="cinema-status-pill unknown">{detail.year}</span>}
                  {detail.area && <span className="cinema-status-pill unknown">{detail.area}</span>}
                  {detail.typeName && <span className="cinema-status-pill unknown">{detail.typeName}</span>}
                  {detail.remarks && <span className="cinema-status-pill unknown">{detail.remarks}</span>}
                </div>
                {(detail.director || detail.actors) && (
                  <div className="muted" style={{ fontSize: 12.5 }}>
                    {detail.director && <span>导演：{detail.director}　</span>}
                    {detail.actors && <span>主演：{detail.actors}</span>}
                  </div>
                )}
                {detail.summary && <p className="cinema-meta-summary">{detail.summary}</p>}
              </div>
            </section>
          )}
        </div>

        <aside className="cinema-play-side">
          {detail && (
            <section className="cinema-panel">
              <div className="cinema-panel-head">
                <h2>选集（{episodes.length}）</h2>
                <div className="row-inline" style={{ gap: 8, flexWrap: 'wrap' }}>
                  {currentEpisode?.kind === 'hls' && (
                    <label className="row-inline muted" style={{ gap: 5, fontSize: 12 }} title="过滤 .m3u8 插播广告切片">
                      <span>去广告</span>
                      <Switch checked={adFilter && !proxyFallbackDirect} onChange={toggleAdFilter} ariaLabel="开启 HLS 去广告清单代理" />
                    </label>
                  )}
                  <label className="row-inline muted" style={{ gap: 6, fontSize: 12 }}>
                    <span>连播</span>
                    <Switch checked={autoNext} onChange={toggleAutoNext} ariaLabel="播完自动下一集" />
                  </label>
                  <button
                    type="button"
                    className="btn ghost mini"
                    aria-pressed={reverseOrder}
                    onClick={() => setReverseOrder(v => !v)}
                    title="切换正/倒序"
                  >
                    <ArrowDownUp size={13} />
                    <span>{reverseOrder ? '倒序' : '正序'}</span>
                  </button>
                </div>
              </div>

              {detail.playLines.length > 1 && (
                <div className="cinema-filter-row" style={{ marginBottom: 10 }}>
                  {detail.playLines.map((line, idx) => (
                    <button
                      key={`${line.name}-${idx}`}
                      type="button"
                      aria-pressed={idx === lineIndex}
                      className={'cinema-chip' + (idx === lineIndex ? ' is-active' : '')}
                      onClick={() => selectLine(idx)}
                    >
                      <span>{line.name}</span>
                      {line.m3u8 && <span className="muted">M3U8</span>}
                    </button>
                  ))}
                </div>
              )}

              {chunkCount > 1 && (
                <div className="cinema-filter-row" style={{ marginBottom: 10 }}>
                  {Array.from({ length: chunkCount }, (_, c) => {
                    const start = c * EP_CHUNK_SIZE + 1
                    const end = Math.min(episodes.length, (c + 1) * EP_CHUNK_SIZE)
                    return (
                      <button
                        key={c}
                        type="button"
                        aria-pressed={c === chunkIndex}
                        className={'cinema-chip' + (c === chunkIndex ? ' is-active' : '')}
                        onClick={() => setChunkIndex(c)}
                      >
                        {start}-{end}
                      </button>
                    )
                  })}
                </div>
              )}

              {visibleEpisodes.length > 0 ? (
                <div className="cinema-ep-grid">
                  {visibleEpisodes.map(({ ep, idx }) => (
                    <button
                      key={`${ep.ordinal}-${ep.url}`}
                      type="button"
                      aria-current={idx === epIndex ? 'true' : undefined}
                      className={'cinema-ep-btn' + (idx === epIndex ? ' is-active' : '')}
                      title={`${ep.title}（${ep.kind.toUpperCase()}）`}
                      onClick={() => selectEpisode(idx)}
                    >
                      {ep.title}
                    </button>
                  ))}
                </div>
              ) : (
                <p className="muted" style={{ margin: 0 }}>当前线路无剧集。</p>
              )}
            </section>
          )}

          <section className="cinema-panel">
            <div className="cinema-panel-head">
              <h3>
                <Server size={14} style={{ verticalAlign: -2, marginRight: 6 }} />
                多源切换（{siblings.length}）
              </h3>
              <button
                type="button"
                className="btn ghost mini"
                disabled={siblingsLoading || !effectiveSearchTitle}
                onClick={() => setSiblingsTick(t => t + 1)}
              >
                <RefreshCw size={12} className={siblingsLoading ? 'spin' : ''} />
                <span>{siblingsLoading ? '聚合中…' : '刷新'}</span>
              </button>
            </div>
            {siblingsError ? (
              <div className="cinema-alert" role="alert" style={{ marginBottom: 0 }}>
                <span>{siblingsError}</span>
                <button type="button" className="btn ghost mini" onClick={() => setSiblingsTick(t => t + 1)}>重试</button>
              </div>
            ) : siblings.length === 0 && !siblingsLoading ? (
              <p className="muted" style={{ margin: 0, fontSize: 12.5 }}>
                暂无更多同名备选片源，可在影视首页尝试修改关键词搜索。
              </p>
            ) : (
              <div className="cinema-source-list">
                {siblings.map(hit => {
                  const isCur = hit.sourceKey === sourceKey && hit.vodId === vodId
                  return (
                    <button
                      key={`${hit.sourceKey}:${hit.vodId}`}
                      type="button"
                      aria-current={isCur ? 'true' : undefined}
                      className={'cinema-source-item' + (isCur ? ' is-active' : '')}
                      onClick={() => switchSource(hit)}
                    >
                      <div className="cinema-source-item-main">
                        <div className="cinema-source-item-title">
                          {hit.sourceName}
                          {hit.title !== detail?.title && (
                            <span className="muted" style={{ fontWeight: 400, marginLeft: 6 }}>
                              {hit.title}
                            </span>
                          )}
                        </div>
                        <div className="cinema-source-item-sub">
                          {[hit.remarks, hit.episodeCount > 0 ? `${hit.episodeCount}集` : '', `${hit.latencyMs}ms`]
                            .filter(Boolean).join(' · ')}
                        </div>
                      </div>
                      {hit.hasM3u8 && <span className="cinema-status-pill ok">M3U8</span>}
                    </button>
                  )
                })}
              </div>
            )}
          </section>
        </aside>
      </div>
    </main>
  )
}
