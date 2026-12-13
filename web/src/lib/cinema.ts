import { useEffect, useEffectEvent, useState } from 'react'
import {
  cinemaApi, type CinemaSearchHit, type CinemaSourcePublic, type CinemaSourceStatus,
  type CinemaVodSummary, type DoubanItem, type TmdbItem,
} from '../api'

export type CinemaWork = TmdbItem | DoubanItem | CinemaVodSummary
export type MediaType = 'movie' | 'tv'

export function workKey(item: CinemaWork | { sourceKey: string; vodId: string }) {
  if ('tmdbId' in item) return 'tmdb:' + item.tmdbId
  if ('doubanId' in item) return 'douban:' + item.doubanId
  return item.sourceKey + ':' + item.vodId
}

export function poster(item: CinemaWork) {
  return 'coverProxyUrl' in item ? item.coverProxyUrl : item.cover
}

export function detailUrlFromSource(sourceKey: string, vodId: string) {
  return '/cinema/detail?' + new URLSearchParams({ source: sourceKey, id: vodId })
}

export function detailUrl(item: CinemaWork, type: MediaType = 'movie') {
  if ('vodId' in item) return detailUrlFromSource(item.sourceKey, item.vodId)
  if ('tmdbId' in item) return `/cinema/detail?provider=tmdb&type=${type}&id=${item.tmdbId}`
  const params = new URLSearchParams({ provider: 'douban', type, id: item.doubanId })
  if (item.title) params.set('title', item.title)
  if (item.rate) params.set('rate', item.rate)
  if (item.coverProxyUrl) params.set('cover', item.coverProxyUrl)
  return '/cinema/detail?' + params
}

export function detailPlayUrl(item: CinemaWork, type?: MediaType) {
  return 'vodId' in item ? playUrl(item) : detailUrl(item, type) + '#episodes'
}

export function playUrl(
  item: { sourceKey: string; vodId: string; title: string },
  line?: number,
  ordinal?: number,
  tmdb?: { type: MediaType; id: number } | null,
) {
  const params = new URLSearchParams({ source: item.sourceKey, id: item.vodId, q: item.title })
  if (line !== undefined) params.set('line', String(line))
  if (ordinal !== undefined) params.set('ep', String(ordinal))
  if (tmdb && tmdb.id > 0) {
    params.set('tmdbType', tmdb.type)
    params.set('tmdbId', String(tmdb.id))
  }
  return '/cinema/play?' + params
}

export function preferredSource(sources: CinemaSourcePublic[]) {
  return sources.find(s => s.lastStatus === 'OK') ?? sources.find(s => s.lastStatus !== 'FAILED') ?? sources[0]
}

// key 包含本次请求的全部有效条件。切换后立即隐藏上一页，过期响应不能覆盖新结果。
export function useCinemaRequest<T>(key: string | null, load: () => Promise<T>) {
  const [attempt, setAttempt] = useState(0)
  const [result, setResult] = useState<{ key: string; attempt: number; data?: T; failed?: boolean; error?: unknown }>()
  const request = useEffectEvent(load)
  useEffect(() => {
    if (key === null) return
    let active = true
    request().then(data => {
      if (active) setResult({ key, attempt, data })
    }).catch(error => {
      if (active) setResult({ key, attempt, failed: true, error })
    })
    return () => { active = false }
  }, [key, attempt])
  const current = result?.key === key && result.attempt === attempt ? result : undefined
  return {
    data: current?.data, loading: key !== null && !current, failed: current?.failed, error: current?.error,
    retry: () => setAttempt(n => n + 1),
  }
}

export function useCinemaSources(enabled: boolean) {
  return useCinemaRequest(enabled ? 'sources' : null, async () => (await cinemaApi.sources()).items)
}

interface SourceEvent {
  status: CinemaSourceStatus
  items: CinemaSearchHit[]
  sourcePriority: number
}

const emptyStream = {
  items: [] as CinemaSearchHit[],
  arrivals: [] as CinemaSearchHit[],
  sourceStatuses: [] as CinemaSourceStatus[],
  totalSources: 0, done: false, interrupted: false, failed: false,
}

export function useCinemaSearchStream(query: string | null) {
  const [attempt, setAttempt] = useState(0)
  const [result, setResult] = useState<typeof emptyStream & { query: string; attempt: number }>()
  useEffect(() => {
    if (query === null) return
    const es = new EventSource('/api/v1/cinema/search/stream?q=' + encodeURIComponent(query))
    const hits = new Map<string, CinemaSearchHit>()
    const statuses = new Map<string, CinemaSourceStatus>()
    const priorities = new Map<string, number>()
    let closed = false
    let snapshot = { ...emptyStream, query, attempt }
    setResult(snapshot)

    function close() {
      closed = true
      es.close()
    }
    function finish(interrupted: boolean) {
      if (closed) return
      close()
      setResult({ ...snapshot, done: true, interrupted, failed: interrupted && hits.size === 0 })
    }
    function rank(a: CinemaSearchHit, b: CinemaSearchHit) {
      return b.matchScore - a.matchScore || Number(b.hasM3u8) - Number(a.hasM3u8)
        || priorities.get(a.sourceKey)! - priorities.get(b.sourceKey)! || a.latencyMs - b.latencyMs
    }
    es.addEventListener('start', event => {
      if (closed) return
      try {
        snapshot = { ...snapshot, totalSources: JSON.parse(event.data).totalSources }
        setResult(snapshot)
      } catch {
        finish(true)
      }
    })
    es.addEventListener('source', event => {
      if (closed) return
      try {
        const { status, items, sourcePriority }: SourceEvent = JSON.parse(event.data)
        statuses.set(status.sourceKey, status)
        priorities.set(status.sourceKey, sourcePriority)
        // 同批内部优先最佳匹配，跨批保留到达顺序，详情页下拉列表只追加。
        for (const hit of items.sort(rank)) {
          const key = workKey(hit)
          if (!hits.has(key)) hits.set(key, hit)
        }
        if (hits.size !== snapshot.items.length) {
          const arrivals = [...hits.values()]
          snapshot = { ...snapshot, arrivals, items: [...arrivals].sort(rank) }
        }
        snapshot = { ...snapshot, sourceStatuses: [...statuses.values()] }
        setResult(snapshot)
      } catch {
        finish(true)
      }
    })
    es.addEventListener('done', () => finish(false))
    es.onerror = () => finish(true)
    return close
  }, [query, attempt])

  const state = result?.query === query && result.attempt === attempt ? result : emptyStream
  return {
    ...state, streaming: query !== null && !state.done, completedSources: state.sourceStatuses.length,
    retry: () => setAttempt(n => n + 1),
  }
}
