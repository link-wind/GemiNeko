import {
  AlertTriangle, ArrowLeft, ArrowRight, ArrowUpDown, ChevronDown, ChevronUp,
  ExternalLink, Film, Lightbulb, Radio, RectangleHorizontal, RefreshCw,
  Server, Share2, ShieldCheck, Sparkles, Star,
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
  type TmdbDetail,
} from '../api'
import { useAuth } from '../auth'
import { CinemaCard } from '../components/CinemaDiscovery'
import { CheckCircleIcon, HeartIcon } from '../components/Icons'
import Player from '../components/Player'
import { useToast } from '../components/Toast'
import EmptyState from '../components/ui/EmptyState'
import Switch from '../components/ui/Switch'
import { pageTitle } from '../lib/brand'
import { detailUrlFromSource, useCinemaSearchStream, workKey, type CinemaWork, type MediaType } from '../lib/cinema'
import { latestProgress, saveLocalProgress } from '../lib/cinemaProgress'
import type { HlsAdCleanStats } from '../lib/hlsAdFilter'

type HlsAdStage = 'client' | 'proxy' | 'direct'

const AD_FILTER_STORAGE_KEY = 'ms-cinema-adfilter'
const EP_CHUNK_SIZE = 20
const SERVER_SYNC_INTERVAL_MS = 8000

function cleanEpSub(ep: CinemaPlayEpisode): string {
  const raw = (ep.title ?? '').trim()
  if (!raw) return ''
  if (/^(?:第?\s*0*\d+\s*[集话話回期]?|ep\.?\s*0*\d+)$/i.test(raw)) return ''
  return raw
}

function inferMediaType(detail: CinemaVodDetail | null, episodeCount: number): MediaType {
  const category = detail?.typeName ?? ''
  if (/电影|片$/.test(category)) return 'movie'
  if (/剧|连续|综艺|动漫/.test(category)) return 'tv'
  return episodeCount > 1 ? 'tv' : 'movie'
}

function normTitleKey(raw: string): string {
  return raw.toLowerCase().replace(/[\s\p{P}\p{S}]+/gu, '')
}

/** 影视多源聚合播放页：复用全站 <Player />，支持客户端 HLS 去广告、登录态云端收藏/进度同步、无感换源与相似推荐。 */
export default function CinemaPlay() {
  const { me, loading: authLoading } = useAuth()
  const meId = me?.id ?? null
  const { showToast } = useToast()
  const [params, setParams] = useSearchParams()

  const sourceKey = (params.get('source') ?? '').trim()
  const vodId = (params.get('id') ?? '').trim()
  const queryTitle = (params.get('q') ?? '').trim()
  const urlEpParam = (params.get('ep') ?? '').trim()
  const rawTmdbType = (params.get('tmdbType') ?? '').trim()
  const tmdbType: MediaType | null = rawTmdbType === 'movie' || rawTmdbType === 'tv' ? rawTmdbType : null
  const rawTmdbId = (params.get('tmdbId') ?? '').trim()
  const tmdbId = /^\d+$/.test(rawTmdbId) && Number(rawTmdbId) > 0 ? Number(rawTmdbId) : 0

  const urlLineParam = params.get('line') ?? ''
  const requestedLine = /^\d+$/.test(urlLineParam) ? Number(urlLineParam) : -1

  const [detail, setDetail] = useState<CinemaVodDetail | null>(null)
  const [tmdbMeta, setTmdbMeta] = useState<TmdbDetail | null>(null)
  const [tmdbLoading, setTmdbLoading] = useState(false)
  const [similarItems, setSimilarItems] = useState<CinemaWork[]>([])
  const [similarIsTmdb, setSimilarIsTmdb] = useState(false)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [reloadTick, setReloadTick] = useState(0)

  const [lineIndex, setLineIndex] = useState(0)
  const [epIndex, setEpIndex] = useState(0)
  const [resumeMs, setResumeMs] = useState(0)
  const [playNonce, setPlayNonce] = useState(0)
  const [fatalError, setFatalError] = useState(false)

  // HLS 去广告开关（默认开启；优先浏览器端 pLoader 就地清洗 → 失败自动回退站内代理 → 再失败回退原始直连）
  const [adFilter, setAdFilter] = useState(() => {
    try { return localStorage.getItem(AD_FILTER_STORAGE_KEY) !== 'off' } catch { return true }
  })
  const [hlsAdStage, setHlsAdStage] = useState<HlsAdStage>('client')
  const [adCleanStats, setAdCleanStats] = useState<HlsAdCleanStats | null>(null)

  // 云端收藏状态（仅登录态加载）
  const [favStatus, setFavStatus] = useState<'none' | 'WATCHING' | 'COMPLETED'>('none')
  const [favBusy, setFavBusy] = useState(false)

  const [widescreen, setWidescreen] = useState(false)
  const [lightsOff, setLightsOff] = useState(false)
  const [reverseOrder, setReverseOrder] = useState(false)
  const [expandSummary, setExpandSummary] = useState(false)
  const [autoNext, setAutoNext] = useState(() => {
    try { return localStorage.getItem('ms-autoplay') !== 'off' } catch { return true }
  })
  const [chunkIndex, setChunkIndex] = useState(0)

  // 切源保留的集序与播放位置；实时播放进度、服务端版本号与当前激活集标识
  const pendingSwitchRef = useRef<{ ordinal: number; resumeMs: number } | null>(null)
  const currentPosMsRef = useRef(0)
  const currentDurMsRef = useRef<number | null>(null)
  const activePlayKeyRef = useRef('')
  const detailSeqRef = useRef(0)
  const activeEpBtnRef = useRef<HTMLButtonElement>(null)
  const serverVersionRef = useRef(0)
  const serverProgressKeyRef = useRef('')
  const lastServerSyncAtRef = useRef(0)
  const syncInFlightRef = useRef(false)
  const pendingSyncRef = useRef<{
    itemKey: string
    payload: Omit<import('../api').CinemaProgressSaveInput, 'expectedVersion'>
  } | null>(null)
  const appliedUrlEpRef = useRef('')
  const appliedUrlLineRef = useRef(-1)
  const latestUnmountSnapRef = useRef<{
    detail: CinemaVodDetail
    lineIndex: number
    ep: CinemaPlayEpisode
  } | null>(null)

  // 从详情页底部选集进入时，播放器应立即可见。
  useEffect(() => { window.scrollTo(0, 0) }, [])

  // 若 URL 携带 TMDB 上下文，并行拉取已缓存的 TMDB 详情（高清代理封面、评分、简介与相似影片推荐）
  useEffect(() => {
    if (!tmdbType || !tmdbId) {
      setTmdbMeta(null)
      setTmdbLoading(false)
      return
    }
    let cancelled = false
    setTmdbMeta(null)
    setTmdbLoading(true)
    cinemaApi.tmdbDetail(tmdbType, tmdbId)
      .then(meta => { if (!cancelled) setTmdbMeta(meta) })
      .catch(() => { if (!cancelled) setTmdbMeta(null) })
      .finally(() => { if (!cancelled) setTmdbLoading(false) })
    return () => { cancelled = true }
  }, [tmdbType, tmdbId])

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
    setHlsAdStage('client')
    setAdCleanStats(null)
    serverVersionRef.current = 0
    serverProgressKeyRef.current = `${sourceKey}:${vodId}`
    pendingSyncRef.current = null
    appliedUrlEpRef.current = urlEpParam
    appliedUrlLineRef.current = requestedLine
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
        const saved = latestProgress(sourceKey, vodId, serverSnap)
        const urlEp = Number.parseInt(urlEpParam, 10)
        const savedLineValid = saved != null
          && Number.isInteger(saved.lineIndex)
          && saved.lineIndex >= 0
          && saved.lineIndex < d.playLines.length
        const targetLineIdx = d.playLines[requestedLine] ? requestedLine : savedLineValid ? saved.lineIndex : 0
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
          nextResume = byOrd >= 0 && Number.isFinite(saved.positionMs) ? Math.max(0, saved.positionMs) : 0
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

  // URL 采用从零开始的线路索引和片源原始集序。内部切集/切线时已同步标识，不重置续播位置。
  useEffect(() => {
    if (!detail || detail.sourceKey !== sourceKey || detail.vodId !== vodId) return
    if (urlEpParam === appliedUrlEpRef.current && requestedLine === appliedUrlLineRef.current) return
    appliedUrlEpRef.current = urlEpParam
    appliedUrlLineRef.current = requestedLine
    const nextLine = detail.playLines[requestedLine] ? requestedLine : lineIndex
    const ordinal = Number(urlEpParam) || detail.playLines[lineIndex]?.episodes[epIndex]?.ordinal
    const idx = detail.playLines[nextLine]?.episodes.findIndex(e => e.ordinal === ordinal) ?? -1
    if (idx < 0 && nextLine === lineIndex) return
    setLineIndex(nextLine)
    setEpIndex(Math.max(0, idx))
    setResumeMs(0)
    currentPosMsRef.current = 0
    currentDurMsRef.current = null
    setFatalError(false)
    setHlsAdStage('client')
    setAdCleanStats(null)
    setChunkIndex(Math.floor(Math.max(0, idx) / EP_CHUNK_SIZE))
  }, [sourceKey, vodId, urlEpParam, requestedLine, detail, lineIndex, epIndex])

  // SSE 流式聚合同名备选片源：复用后端单源缓存，详情页进入毫秒级秒出，冷搜 ~300ms 首条即出。
  const effectiveSearchTitle = (detail?.title || queryTitle).trim()
  const siblingsStream = useCinemaSearchStream(effectiveSearchTitle || null)
  const siblings = siblingsStream.items
  const siblingsLoading = siblingsStream.streaming
  const siblingsError = siblingsStream.failed
    ? '备选片源聚合失败，请点击重试。'
    : siblingsStream.interrupted && !siblings.length
      ? '备选片源连接中断，请点击重试。'
      : ''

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
  const isHlsPlayable = playableDirect && currentEpisode.kind === 'hls'
  const hlsMode: HlsAdStage = isHlsPlayable && adFilter ? hlsAdStage : 'direct'
  const useClientAdFilter = isHlsPlayable && hlsMode === 'client'
  const useHlsProxy = isHlsPlayable && hlsMode === 'proxy'
  const playerSrc = playableDirect && !fatalError
    ? (useHlsProxy && detail
      ? cinemaApi.hlsPlaylistUrl(detail.sourceKey, detail.vodId, effectiveLineIdx, effectiveEpIdx, true)
      : currentEpisode.url)
    : null
  const playerKind = playableDirect && !fatalError ? (currentEpisode.kind as 'hls' | 'mp4') : null

  const handleAdCleaned = useCallback((stats: HlsAdCleanStats) => {
    setAdCleanStats(stats)
  }, [])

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
      coverUrl: targetDetail.cover,
      episodeLabel: targetEp.title,
      durationMs: durMs,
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
    setHlsAdStage('client')
    setAdCleanStats(null)
    setFatalError(false)
    setResumeMs(currentPosMsRef.current)
    setPlayNonce(n => n + 1)
    try { localStorage.setItem(AD_FILTER_STORAGE_KEY, next ? 'on' : 'off') } catch { /* ignore */ }
    showToast(next ? '已开启 HLS 客户端去广告' : '已关闭去广告，切换片源原始直连', 'info')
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
    setHlsAdStage('client')
    setAdCleanStats(null)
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
    setHlsAdStage('client')
    setAdCleanStats(null)
    setChunkIndex(Math.floor(nextIdx / EP_CHUNK_SIZE))
    if (urlLineParam || urlEpParam) {
      const next = new URLSearchParams(params)
      next.set('line', String(nextLineIdx))
      appliedUrlLineRef.current = nextLineIdx
      if (urlEpParam && nextEp) {
        next.set('ep', String(nextEp.ordinal))
        appliedUrlEpRef.current = String(nextEp.ordinal)
      }
      setParams(next, { replace: true })
    }
  }, [detail, currentEpisode, effectiveEpIdx, persistProgressFor, params, setParams, urlEpParam, urlLineParam])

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
    if (tmdbType && tmdbId > 0) {
      next.set('tmdbType', tmdbType)
      next.set('tmdbId', String(tmdbId))
    }
    setParams(next)
    showToast(`正在切换至「${hit.sourceName}」…`, 'info')
  }, [sourceKey, vodId, detail, currentEpisode, lineIndex, persistProgressFor, effectiveSearchTitle, tmdbType, tmdbId, setParams, showToast])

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
    if (useClientAdFilter) {
      setHlsAdStage('proxy')
      setAdCleanStats(null)
      setResumeMs(currentPosMsRef.current)
      setPlayNonce(n => n + 1)
      showToast('浏览器直连受限，已自动切换站内去广告代理…', 'info')
      return
    }
    if (useHlsProxy) {
      setHlsAdStage('direct')
      setAdCleanStats(null)
      setResumeMs(currentPosMsRef.current)
      setPlayNonce(n => n + 1)
      showToast('去广告代理加载失败，已自动回退原始直连…', 'info')
      return
    }
    setFatalError(true)
    showToast('当前片源视频流加载失败，可一键切换其他线路或片源。', 'error')
  }, [useClientAdFilter, useHlsProxy, showToast])

  const handleEnded = useCallback(() => {
    if (autoNext && epIndex + 1 < episodes.length) {
      selectEpisode(epIndex + 1)
    }
  }, [autoNext, epIndex, episodes.length, selectEpisode])

  const orderedEpisodes = useMemo(() => {
    const indexed = episodes.map((ep, idx) => ({ ep, idx }))
    return reverseOrder ? indexed.reverse() : indexed
  }, [episodes, reverseOrder])

  const needsChunks = orderedEpisodes.length > EP_CHUNK_SIZE
  const chunks = useMemo(() => {
    if (!needsChunks) return []
    const out: { label: string; items: { ep: CinemaPlayEpisode; idx: number }[] }[] = []
    for (let i = 0; i < orderedEpisodes.length; i += EP_CHUNK_SIZE) {
      const slice = orderedEpisodes.slice(i, i + EP_CHUNK_SIZE)
      const firstNo = String(slice[0].ep.ordinal).padStart(2, '0')
      const lastNo = String(slice[slice.length - 1].ep.ordinal).padStart(2, '0')
      out.push({ label: `${firstNo}–${lastNo}`, items: slice })
    }
    return out
  }, [orderedEpisodes, needsChunks])

  const safeChunkIndex = needsChunks ? Math.min(chunkIndex, Math.max(0, chunks.length - 1)) : 0
  const visibleEpisodes = needsChunks ? (chunks[safeChunkIndex]?.items ?? orderedEpisodes) : orderedEpisodes
  const hasManyChunks = chunks.length > 6

  // 切换集数或排序时定位到包含当前集的分段并让高亮剧集在选集盒内居中
  useEffect(() => {
    if (!needsChunks) { setChunkIndex(0); return }
    const pos = orderedEpisodes.findIndex(item => item.idx === effectiveEpIdx)
    if (pos >= 0) setChunkIndex(Math.floor(pos / EP_CHUNK_SIZE))
  }, [effectiveEpIdx, needsChunks, orderedEpisodes])

  useEffect(() => {
    const el = activeEpBtnRef.current
    if (!el) return
    const parent = el.parentElement
    if (!parent) return
    const targetTop = el.offsetTop - parent.clientHeight / 2 + el.clientHeight / 2
    parent.scrollTo({ top: Math.max(0, targetTop), behavior: 'smooth' })
  }, [effectiveEpIdx, safeChunkIndex])

  const handleShare = useCallback(() => {
    const url = window.location.href
    void navigator.clipboard?.writeText(url)
      .then(() => showToast('已复制当前播放页链接', 'success'))
      .catch(() => showToast(url, 'info'))
  }, [showToast])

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
                setHlsAdStage('client')
                setAdCleanStats(null)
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

  const effectiveMediaType: MediaType = tmdbType ?? inferMediaType(detail, episodes.length)
  const effectiveCover = tmdbMeta?.coverProxyUrl || detail?.cover || ''
  const effectiveSummary = tmdbMeta?.overview || detail?.summary || ''
  const effectiveDirector = tmdbMeta?.directors?.length ? tmdbMeta.directors.join(' / ') : (detail?.director || '')
  const effectiveActors = tmdbMeta?.cast?.length ? tmdbMeta.cast.join(' / ') : (detail?.actors || '')
  const tmdbRateNum = tmdbMeta?.rate ? Number.parseFloat(tmdbMeta.rate) : NaN
  const hasTmdbRate = Number.isFinite(tmdbRateNum) && tmdbRateNum > 0

  // 相似推荐 / 猜你喜欢：优先使用 TMDB 相似影片；无 TMDB 上下文或 TMDB 无推荐时回退豆瓣热门或同源推荐
  useEffect(() => {
    if (!sourceKey || !vodId) {
      setSimilarItems([])
      setSimilarIsTmdb(false)
      return
    }
    if (tmdbLoading) return
    const curTitleKey = normTitleKey(tmdbMeta?.title || detail?.title || queryTitle)
    if (tmdbMeta && tmdbMeta.recommendations.length > 0) {
      const picked = tmdbMeta.recommendations
        .filter(item => item.tmdbId !== tmdbMeta.tmdbId && normTitleKey(item.title) !== curTitleKey)
        .slice(0, 8)
      setSimilarItems(picked)
      setSimilarIsTmdb(true)
      return
    }
    if (!detail) {
      setSimilarItems([])
      setSimilarIsTmdb(false)
      return
    }
    let cancelled = false
    const filterSelf = <T extends CinemaWork>(list: T[]) => list
      .filter(item => {
        if ('vodId' in item && item.sourceKey === detail.sourceKey && item.vodId === detail.vodId) return false
        return !curTitleKey || normTitleKey(item.title) !== curTitleKey
      })
      .slice(0, 8)

    void cinemaApi.doubanDiscover({
      type: effectiveMediaType,
      tag: '热门',
      sort: 'recommend',
      page: 1,
      limit: 12,
    })
      .then(page => {
        if (cancelled) return
        const filtered = filterSelf(page.items)
        if (filtered.length > 0) {
          setSimilarItems(filtered)
          setSimilarIsTmdb(false)
          return
        }
        return cinemaApi.latest(detail.sourceKey, { page: 1 }).then(latest => {
          if (!cancelled) {
            setSimilarItems(filterSelf(latest.items))
            setSimilarIsTmdb(false)
          }
        })
      })
      .catch(() => cinemaApi.latest(detail.sourceKey, { page: 1 })
        .then(latest => {
          if (!cancelled) {
            setSimilarItems(filterSelf(latest.items))
            setSimilarIsTmdb(false)
          }
        })
        .catch(() => {
          if (!cancelled) {
            setSimilarItems([])
            setSimilarIsTmdb(false)
          }
        }))
    return () => { cancelled = true }
  }, [sourceKey, vodId, tmdbLoading, tmdbMeta, detail, queryTitle, effectiveMediaType])

  if (!sourceKey || !vodId) {
    return (
      <main className="watch-page watch-page-v2 is-cinema">
        <EmptyState
          icon={<Film size={28} />}
          title="缺少影片参数"
          description="请从影视专区选择一部电影或剧集进入播放页。"
          action={<Link to="/cinema" className="btn primary">返回影视空间</Link>}
        />
      </main>
    )
  }

  const detailHref = tmdbType && tmdbId > 0
    ? `/cinema/detail?provider=tmdb&type=${tmdbType}&id=${tmdbId}`
    : detailUrlFromSource(sourceKey, vodId)
  const displayTitle = detail?.title || tmdbMeta?.title || queryTitle || '播放中'
  const epHeading = currentEpisode?.title || (currentEpisode ? `第 ${currentEpisode.ordinal} 集` : '')
  const hasPrev = effectiveEpIdx > 0
  const hasNext = effectiveEpIdx + 1 < episodes.length
  const streamProgressLabel = siblingsLoading && siblingsStream.totalSources > 0
    ? `${siblingsStream.completedSources}/${siblingsStream.totalSources}`
    : null

  return (
    <main className={'watch-page watch-page-v2 is-cinema' + (lightsOff ? ' is-lights-off' : '')}>
      {lightsOff && (
        <div
          className="watch-lights-backdrop"
          onClick={() => setLightsOff(false)}
          aria-label="点击退出关灯模式"
        />
      )}

      {/* 顶部双行标题头：与番剧播放页 EpisodePlayerShell 像素级统一 */}
      <header className="watch-head-v2">
        <div className="watch-head-row1">
          <div className="watch-head-title-group">
            <h1>
              <Link to={detailHref} className="watch-head-link">{displayTitle}</Link>
            </h1>
            {epHeading && <span className="watch-head-ep">{epHeading}</span>}
            {detail?.typeName && <span className="watch-head-badge is-cyan">{detail.typeName}</span>}
            {(detail?.remarks || episodes.length > 0) && (
              <span className="watch-head-badge tabular-nums">
                {[detail?.remarks, episodes.length > 1 ? `共 ${episodes.length} 集` : ''].filter(Boolean).join(' · ')}
              </span>
            )}
          </div>

          {hasTmdbRate && (
            <div className="watch-rating-pill tabular-nums" title="TMDB 影片评分">
              <span className="wrp-score">
                <Star size={14} fill="currentColor" />
                {tmdbRateNum.toFixed(1)}
              </span>
              <span className="wrp-sep" aria-hidden="true" />
              <span className="wrp-lbl">TMDB 评分</span>
            </div>
          )}
        </div>

        <div className="watch-head-row2">
          <div className="watch-head-meta">
            {detail?.sourceName && <span>片源：{detail.sourceName}</span>}
            {currentLine && <span>线路：{currentLine.name}</span>}
            {detail?.year && <span className="tabular-nums">{detail.year}</span>}
            {detail?.area && <span>{detail.area}</span>}
            {useClientAdFilter && (
              <span
                className="cinema-head-proxy"
                title={
                  adCleanStats && adCleanStats.removedSegments > 0
                    ? `浏览器端已清洗 ${adCleanStats.removedSegments} 个广告分片（约 ${adCleanStats.removedDurationSec} 秒），视频流直连播放`
                    : '浏览器端就地清洗 .m3u8 广告切片，视频流直连播放'
                }
              >
                <ShieldCheck size={13} />
                <span>
                  {adCleanStats && adCleanStats.removedSegments > 0
                    ? `已跳过 ${adCleanStats.removedDurationSec}s 广告`
                    : '客户端去广告'}
                </span>
              </span>
            )}
            {useHlsProxy && (
              <span className="cinema-head-proxy" title="仅清洗 .m3u8 广告段，媒体分片直连 CDN">
                <ShieldCheck size={13} />
                <span>去广告代理</span>
              </span>
            )}
            <Link to={detailHref} className="watch-head-detail-link">影片详情 →</Link>
          </div>
        </div>
      </header>

      {/* 12 列（8:4）影院主网格，支持一键切换宽屏模式 */}
      <div className={'watch-grid-v2' + (widescreen ? ' is-widescreen' : '')}>
        {/* 左主栏（8fr） */}
        <div className="watch-main-v2">
          <div className="watch-stage-wrap">
            <Player
              key={`${sourceKey}:${vodId}:${lineIndex}:${epIndex}:${hlsMode}:${playNonce}`}
              src={playerSrc}
              kind={playerKind}
              resumeMs={resumeMs}
              poster={effectiveCover || null}
              overlay={playerOverlay}
              widescreen={widescreen}
              lightsOff={lightsOff}
              hlsAdFilter={isHlsPlayable ? { enabled: useClientAdFilter, onCleaned: handleAdCleaned } : undefined}
              onToggleWidescreen={() => setWidescreen(v => !v)}
              onToggleLightsOff={() => setLightsOff(v => !v)}
              onPrev={hasPrev ? () => selectEpisode(effectiveEpIdx - 1) : null}
              onNext={hasNext ? () => selectEpisode(effectiveEpIdx + 1) : null}
              onTimeTick={handleTimeTick}
              onProgress={handleProgress}
              onEnded={handleEnded}
              onFatal={handleFatal}
            />

            {/* 紧贴播放器底部的一体化操控栏（与番剧播放页 .watch-dock 完全一致） */}
            <div className="watch-dock">
              <div className="watch-dock-row1">
                <div className="watch-dock-left">
                  <button
                    type="button"
                    className="watch-dock-btn"
                    disabled={!hasPrev}
                    onClick={() => hasPrev && selectEpisode(effectiveEpIdx - 1)}
                    title="上一集 (Shift+P)"
                  >
                    <ArrowLeft size={14} /><span>上一集</span>
                  </button>
                  <button
                    type="button"
                    className="watch-dock-btn"
                    disabled={!hasNext}
                    onClick={() => hasNext && selectEpisode(effectiveEpIdx + 1)}
                    title="下一集 (Shift+N)"
                  >
                    <span>下一集</span><ArrowRight size={14} />
                  </button>
                  <button
                    type="button"
                    className="watch-dock-btn"
                    onClick={() => {
                      setFatalError(false)
                      setHlsAdStage('client')
                      setAdCleanStats(null)
                      setResumeMs(currentPosMsRef.current)
                      setPlayNonce(n => n + 1)
                    }}
                    title="重新加载当前播放线路"
                  >
                    <RefreshCw size={13} /><span>刷新线路</span>
                  </button>
                  {currentEpisode?.kind === 'hls' && (
                    <label className="cinema-dock-switch" title="浏览器端优先清洗 .m3u8 插播广告，受限时自动切换代理兜底">
                      <Switch
                        checked={adFilter && hlsMode !== 'direct'}
                        onChange={toggleAdFilter}
                        label="去广告"
                        ariaLabel="开启 HLS 去广告"
                      />
                    </label>
                  )}
                </div>

                <div className="watch-dock-right">
                  <button
                    type="button"
                    className={'watch-dock-btn' + (widescreen ? ' is-on' : '')}
                    onClick={() => setWidescreen(v => !v)}
                    aria-pressed={widescreen}
                    title="宽屏影院模式 (T)"
                  >
                    <RectangleHorizontal size={14} /><span>{widescreen ? '退出宽屏' : '宽屏'}</span>
                  </button>
                  <button
                    type="button"
                    className={'watch-dock-btn' + (lightsOff ? ' is-on' : '')}
                    onClick={() => setLightsOff(v => !v)}
                    aria-pressed={lightsOff}
                    title="关灯沉浸模式 (L)"
                  >
                    <Lightbulb size={14} /><span>{lightsOff ? '开灯' : '关灯'}</span>
                  </button>
                  <button
                    type="button"
                    className={'watch-fav-pill' + (favStatus !== 'none' ? ' is-fav' : '')}
                    disabled={favBusy}
                    onClick={() => void toggleFavorite()}
                  >
                    <HeartIcon size={14} filled={favStatus !== 'none'} />
                    {favStatus !== 'none' ? '已收藏' : '收藏'}
                  </button>
                  <button
                    type="button"
                    className={'watch-dock-icon' + (favStatus === 'COMPLETED' ? ' is-done' : '')}
                    disabled={favBusy}
                    title={favStatus === 'COMPLETED' ? '已看完（点击改回在看）' : '标记已看完'}
                    aria-label={favStatus === 'COMPLETED' ? '已看完' : '标记已看完'}
                    aria-pressed={favStatus === 'COMPLETED'}
                    onClick={() => void toggleCompleted()}
                  >
                    <CheckCircleIcon size={15} />
                  </button>
                  <button
                    type="button"
                    className="watch-dock-icon"
                    onClick={handleShare}
                    aria-label="复制播放页链接"
                    title="复制播放页链接"
                  >
                    <Share2 size={14} />
                  </button>
                </div>
              </div>
            </div>
          </div>

          {/* 左下方卡 1：剧情简介（与番剧播放页 .watch-synopsis-card 完全一致） */}
          {detail && (effectiveSummary || effectiveDirector || effectiveActors) && (
            <section className="watch-synopsis-card">
              <div className="watch-card-head">
                <h2>
                  <span className="space-accent-bar is-cinema" />
                  剧情简介
                </h2>
                <Link to={detailHref} className="watch-card-more">查看完整资料 →</Link>
              </div>
              {effectiveSummary && (
                <>
                  <p className={'watch-syn-text' + (expandSummary ? ' is-open' : '')}>{effectiveSummary}</p>
                  {effectiveSummary.length > 140 && (
                    <div className="watch-syn-foot">
                      <button type="button" className="watch-ov-more" onClick={() => setExpandSummary(v => !v)}>
                        {expandSummary ? <>收起简介 <ChevronUp size={13} /></> : <>展开完整简介 <ChevronDown size={13} /></>}
                      </button>
                    </div>
                  )}
                </>
              )}
              {(effectiveDirector || effectiveActors) && (
                <p className="cinema-credit">
                  {effectiveDirector && <span>导演：{effectiveDirector}　</span>}
                  {effectiveActors && <span>主演：{effectiveActors}</span>}
                </p>
              )}
            </section>
          )}

          {/* 左下方卡 2：相似推荐 / 猜你喜欢（4 列海报墙，与番剧播放页 .watch-similar-section 完全一致） */}
          {similarItems.length > 0 && (
            <section className="watch-similar-section">
              <div className="watch-card-head" style={{ marginBottom: 14 }}>
                <h2>
                  <span className="space-accent-bar is-cinema" />
                  {similarIsTmdb ? '相似推荐' : '猜你喜欢'}
                </h2>
                <Link to={`/index?kind=cinema&type=${effectiveMediaType}`} className="watch-card-more">
                  更多影视 →
                </Link>
              </div>
              <div className="watch-similar-grid-4">
                {similarItems.map(item => (
                  <CinemaCard
                    key={workKey(item)}
                    item={item}
                    mediaType={effectiveMediaType}
                    genres={similarIsTmdb ? tmdbMeta?.genres : undefined}
                  />
                ))}
              </div>
            </section>
          )}
        </div>

        {/* 右侧 432px 选集、多源切换与资料栏（4fr，与番剧播放页 .watch-side-v2 完全一致） */}
        <aside className="watch-side-v2">
          {/* 卡片 1：选集与线路一体化面板 */}
          {detail && (
            <section className="watch-ep-dock">
              <div className="watch-ep-head">
                <div className="watch-ep-tabs" role="tablist" aria-label="选集列表">
                  <button type="button" role="tab" aria-selected="true" className="watch-ep-tab is-active">
                    正片选集 <span className="tabular-nums">({episodes.length})</span>
                  </button>
                </div>
                <div className="watch-ep-tools">
                  <Switch checked={autoNext} onChange={toggleAutoNext} label="连播" ariaLabel="播完自动下一集" />
                  {episodes.length > 1 && (
                    <button
                      type="button"
                      className="watch-ep-sort-btn"
                      title={reverseOrder ? '当前倒序，点击切换正序' : '当前正序，点击切换倒序'}
                      aria-label="切换剧集正倒序"
                      aria-pressed={reverseOrder}
                      onClick={() => setReverseOrder(v => !v)}
                    >
                      <ArrowUpDown size={14} />
                    </button>
                  )}
                </div>
              </div>

              {needsChunks && (
                <div className={'watch-chunk-bar' + (hasManyChunks ? ' is-scroll' : '')}>
                  <div className="watch-chunk-pills">
                    {chunks.map((c, idx) => (
                      <button
                        key={c.label}
                        type="button"
                        className={'watch-chunk-pill tabular-nums' + (idx === safeChunkIndex ? ' is-active' : '')}
                        onClick={() => setChunkIndex(idx)}
                      >
                        {c.label}
                      </button>
                    ))}
                  </div>
                  {hasManyChunks && (
                    <select
                      className="watch-chunk-select tabular-nums"
                      aria-label="快速跳转集数分段"
                      value={safeChunkIndex}
                      onChange={e => setChunkIndex(Number(e.target.value))}
                    >
                      {chunks.map((c, idx) => (
                        <option key={c.label} value={idx}>第 {c.label} 集</option>
                      ))}
                    </select>
                  )}
                </div>
              )}

              <div className="watch-ep-grid-v2">
                {visibleEpisodes.map(({ ep, idx }) => {
                  const isActive = idx === effectiveEpIdx
                  const sub = cleanEpSub(ep)
                  return (
                    <button
                      key={`${ep.ordinal}-${ep.url}`}
                      ref={isActive ? activeEpBtnRef : undefined}
                      type="button"
                      aria-current={isActive ? 'true' : undefined}
                      className={'watch-ep-tile' + (isActive ? ' is-active' : '')}
                      title={`${ep.title}（${ep.kind.toUpperCase()}）`}
                      onClick={() => selectEpisode(idx)}
                    >
                      <div className="wet-no-row">
                        {isActive && (
                          <span className="watch-eq-bars" aria-hidden="true">
                            <i /><i /><i />
                          </span>
                        )}
                        <span className="wet-no tabular-nums">{String(ep.ordinal).padStart(2, '0')}</span>
                      </div>
                      <span className="wet-sub">{sub || (isActive ? '正在播放' : `第 ${ep.ordinal} 集`)}</span>
                    </button>
                  )
                })}
                {visibleEpisodes.length === 0 && (
                  <p className="muted" style={{ gridColumn: '1 / -1', margin: '12px 0' }}>当前线路暂无剧集</p>
                )}
              </div>

              {detail.playLines.length > 0 && (
                <div className="watch-line-footer">
                  <div className="watch-line-head">
                    <Radio size={14} className="is-cyan" />
                    <span>播放线路</span>
                    <span className="muted tabular-nums" style={{ marginLeft: 'auto', fontSize: 11.5 }}>
                      共 {detail.playLines.length} 条
                    </span>
                  </div>
                  <div className="watch-line-pills">
                    {detail.playLines.map((line, idx) => (
                      <button
                        key={`${line.name}-${idx}`}
                        type="button"
                        aria-pressed={idx === effectiveLineIdx}
                        className={'watch-line-pill' + (idx === effectiveLineIdx ? ' is-active' : '')}
                        onClick={() => selectLine(idx)}
                      >
                        {line.name || `线路 ${idx + 1}`}
                      </button>
                    ))}
                  </div>
                </div>
              )}
            </section>
          )}

          {/* 卡片 2：流式多源切换（复用 SSE + 单源缓存，首条毫秒级到达） */}
          <section className="watch-facts-card">
            <div className="watch-facts-head">
              <h3 className="row-inline" style={{ gap: 6 }}>
                <Server size={14} />
                <span>多源切换</span>
                <span className="muted tabular-nums" style={{ fontSize: 12, fontWeight: 500 }}>
                  {streamProgressLabel ? `(${siblings.length} · ${streamProgressLabel})` : `(${siblings.length})`}
                </span>
              </h3>
              <button
                type="button"
                className="watch-dock-btn is-sm"
                disabled={siblingsLoading || !effectiveSearchTitle}
                onClick={siblingsStream.retry}
              >
                <RefreshCw size={12} className={siblingsLoading ? 'spin' : ''} />
                <span>{siblingsLoading ? '流式聚合中' : '刷新'}</span>
              </button>
            </div>

            {siblingsError ? (
              <div className="cinema-alert" role="alert" style={{ marginBottom: 0 }}>
                <span>{siblingsError}</span>
                <button type="button" className="mini" onClick={siblingsStream.retry}>重试</button>
              </div>
            ) : siblings.length === 0 && siblingsLoading ? (
              <p className="muted" role="status" style={{ margin: 0, fontSize: 12.5 }}>
                正在流式匹配可用片源…
              </p>
            ) : siblings.length === 0 ? (
              <p className="muted" style={{ margin: 0, fontSize: 12.5 }}>
                暂无更多同名备选片源，可前往详情页更换关键词搜索。
              </p>
            ) : (
              <div className="cinema-source-list">
                {siblings.map(hit => {
                  const isCur = hit.sourceKey === sourceKey && hit.vodId === vodId
                  const sub = [
                    hit.remarks,
                    hit.episodeCount > 0 ? `${hit.episodeCount} 集` : '',
                    hit.hasM3u8 ? '直连' : '',
                  ].filter(Boolean).join(' · ')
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
                        {sub && <div className="cinema-source-item-sub">{sub}</div>}
                      </div>
                      {isCur && <span className="watch-facts-type">当前</span>}
                    </button>
                  )
                })}
              </div>
            )}
          </section>

          {/* 卡片 3：影片资料（与番剧播放页 .watch-facts-card 完全一致） */}
          {detail && (
            <section className="watch-facts-card">
              <div className="watch-facts-head">
                <h3>影片资料</h3>
                {detail.typeName && <span className="watch-facts-type">{detail.typeName}</span>}
              </div>
              <dl className="watch-facts-dl">
                {detail.year && (
                  <div className="watch-facts-row">
                    <dt>上映年份</dt>
                    <dd className="tabular-nums">{detail.year}</dd>
                  </div>
                )}
                {detail.area && (
                  <div className="watch-facts-row">
                    <dt>制片地区</dt>
                    <dd>{detail.area}</dd>
                  </div>
                )}
                {detail.director && (
                  <div className="watch-facts-row">
                    <dt>导演</dt>
                    <dd title={detail.director}>{detail.director}</dd>
                  </div>
                )}
                <div className="watch-facts-row">
                  <dt>当前片源</dt>
                  <dd>{detail.sourceName}</dd>
                </div>
                <div className="watch-facts-row">
                  <dt>更新状态</dt>
                  <dd className="tabular-nums">
                    {detail.remarks || (episodes.length > 0 ? `共 ${episodes.length} 集` : '可在线播放')}
                  </dd>
                </div>
              </dl>
            </section>
          )}
        </aside>
      </div>
    </main>
  )
}
