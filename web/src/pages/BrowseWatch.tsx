import { useEffect, useRef, useState } from 'react'
import { useNavigate, useParams } from 'react-router-dom'
import { api, ApiError } from '../api'
import { useAuth } from '../auth'
import EpisodePlayerShell, { type PlayerWorkOverview, type SimilarAnime } from '../components/EpisodePlayerShell'
import { CheckCircleIcon, HeartIcon } from '../components/Icons'
import { useToast } from '../components/Toast'
import { formatAnimeLine } from '../lineLabel'
import { formatEpisodeTitle } from '../lib/mediaFormat'
import { useEpisodePlayback } from '../useEpisodePlayback'

interface BrowseEpisode {
  id: string; title: string; ordinal: number; lineName: string
  lineRank: number; episodeType: 'MAIN' | 'EXTRA'
}
interface BrowseLine { name: string; rank: number; episodes: BrowseEpisode[] }
interface Item {
  id: string; name: string; coverUrl: string; remarks: string; episodeCount: number; workId: string | null
}
interface BrowseEpisodes { item: Item; lines: BrowseLine[]; selectedEpisodeId?: string | null }

interface CatalogDetailMeta {
  item: {
    coverUrl: string
    categoryName?: string | null
    remarks?: string | null
    episodeCount?: number | null
    bangumiSubjectId?: number | null
  }
  bangumiNameCn?: string | null
  rating: number | null
  summary: string | null
  airWeekday?: number | null
  airDate: string | null
  airTime?: string | null
  studio?: string | null
  mediaType?: string | null
  tags: string[]
}

/** 番剧在线播放页：gugu.fan 启发式 8:4 影院布局 + Bangumi 中文主标题统一 + 追番/已看完联动。 */
export default function BrowseWatch() {
  const { itemId, episodeId } = useParams()
  const navigate = useNavigate()
  const { me } = useAuth()
  const { showToast } = useToast()
  const [data, setData] = useState<BrowseEpisodes | null>(null)
  const [line, setLine] = useState('')
  const [tab, setTab] = useState<'MAIN' | 'EXTRA'>('MAIN')
  const [error, setError] = useState('')
  const [favorited, setFavorited] = useState(false)
  const [favStatus, setFavStatus] = useState<'WATCHING' | 'COMPLETED'>('WATCHING')
  const [similar, setSimilar] = useState<SimilarAnime[]>([])
  const [displayTitle, setDisplayTitle] = useState('')
  const [overview, setOverview] = useState<PlayerWorkOverview | null>(null)
  const [loadingExtra, setLoadingExtra] = useState(false)
  const autoRefreshedExtraRef = useRef<string | null>(null)

  const all = data?.lines.flatMap(l => l.episodes) ?? []
  const current = all.find(e => e.id === episodeId) ?? null
  const currentLineName = current?.lineName ?? line
  const currentTab = current?.episodeType ?? tab
  const currentLineEps = (data?.lines.find(l => l.name === currentLineName)?.episodes ?? [])
    .filter(e => e.episodeType === currentTab)
    .sort((a, b) => a.ordinal - b.ordinal)
  const curIdx = current ? currentLineEps.findIndex(e => e.id === current.id) : -1
  const nextEpisodeId = curIdx >= 0 && curIdx < currentLineEps.length - 1
    ? currentLineEps[curIdx + 1].id
    : undefined

  const { status, resumeMs, notice, resolve, saveProgress, resolving, failed } =
    useEpisodePlayback(current?.id, nextEpisodeId)

  useEffect(() => {
    if (!itemId) return
    let cancelled = false
    setError('')
    const query = episodeId ? `?episodeId=${encodeURIComponent(episodeId)}` : ''
    void (async () => {
      try {
        const loaded = await api.get<BrowseEpisodes>(`/api/v1/catalog-items/${itemId}/episodes${query}`)
        if (cancelled) return
        setData(loaded)
        if (loaded.selectedEpisodeId && loaded.selectedEpisodeId !== episodeId) {
          navigate(`/browse/${itemId}/${loaded.selectedEpisodeId}`, { replace: true })
        }
      } catch (e) {
        if (!cancelled) setError(e instanceof ApiError ? e.message : '加载剧集失败')
      }
    })()
    return () => { cancelled = true }
  }, [itemId, episodeId, navigate])

  useEffect(() => {
    if (!itemId) return
    setDisplayTitle('')
    void api.get<CatalogDetailMeta>(`/api/v1/catalog-items/${itemId}`)
      .then(d => {
        if (d.bangumiNameCn) setDisplayTitle(d.bangumiNameCn)
        setOverview({
          coverUrl: d.item.bangumiSubjectId ? `/api/v1/bangumi-covers/${d.item.bangumiSubjectId}?size=large` : d.item.coverUrl,
          rating: d.rating,
          summary: d.summary,
          tags: d.tags,
          categoryName: d.item.categoryName,
          airDate: d.airDate,
          airWeekday: d.airWeekday,
          airTime: d.airTime,
          studio: d.studio,
          mediaType: d.mediaType,
          remarks: d.item.remarks,
          totalEpisodes: d.item.episodeCount,
        })
      })
      .catch(() => setOverview(null))
  }, [itemId])

  useEffect(() => {
    if (!itemId) return
    void api.get<SimilarAnime[]>(`/api/v1/recommendations/anime/${itemId}/similar?limit=8`)
      .then(setSimilar)
      .catch(() => setSimilar([]))
  }, [itemId])

  useEffect(() => {
    if (!itemId || !me) { setFavorited(false); setFavStatus('WATCHING'); return }
    void api.get<{ catalogItemId: string | null; status?: 'WATCHING' | 'COMPLETED' }[]>('/api/v1/me/favorites?type=catalog')
      .then(list => {
        const hit = list.find(f => f.catalogItemId === itemId)
        setFavorited(Boolean(hit))
        setFavStatus(hit?.status === 'COMPLETED' ? 'COMPLETED' : 'WATCHING')
      })
      .catch(() => { /* 收藏状态不可用不影响播放 */ })
  }, [itemId, me])

  useEffect(() => {
    if (!itemId || episodeId || !data) return
    void api.get<{ episodeId?: string }>(`/api/v1/catalog-items/${itemId}/play-target`)
      .then(t => {
        if (t.episodeId) navigate(`/browse/${itemId}/${t.episodeId}`, { replace: true })
      })
      .catch(() => { /* 无剧集时停留 */ })
  }, [itemId, episodeId, data, navigate])

  const finalTitle = displayTitle || data?.item.name || ''

  useEffect(() => {
    if (current) {
      setLine(current.lineName)
      if (current.episodeType === 'EXTRA') setTab('EXTRA')
    }
  }, [current?.id])

  useEffect(() => {
    if (finalTitle) {
      document.title = current
        ? `${finalTitle} · ${formatEpisodeTitle(current.ordinal, current.title)} · GemiNeko`
        : `${finalTitle} · GemiNeko`
    }
  }, [finalTitle, current?.ordinal, current?.title, episodeId])

  async function toggleFavorite() {
    if (!itemId) return
    if (!me) { showToast('请先登录后再追番收藏', 'info'); return }
    try {
      if (favorited) {
        await api.delete(`/api/v1/me/favorites/catalog/${itemId}`)
        setFavorited(false)
        setFavStatus('WATCHING')
        showToast('已取消追番', 'info')
      } else {
        await api.put(`/api/v1/me/favorites/catalog/${itemId}`)
        setFavorited(true)
        setFavStatus('WATCHING')
        showToast('已加入「动画空间」追番', 'success')
      }
    } catch (e) {
      const msg = e instanceof ApiError ? e.message : '收藏操作失败'
      showToast(msg, 'error')
    }
  }

  async function toggleCompleted() {
    if (!itemId) return
    if (!me) { showToast('请先登录后再标记观看状态', 'info'); return }
    const nextStatus = favStatus === 'COMPLETED' ? 'WATCHING' : 'COMPLETED'
    try {
      await api.put(`/api/v1/me/favorites/catalog/${itemId}/status?status=${nextStatus}`)
      setFavorited(true)
      setFavStatus(nextStatus)
      showToast(nextStatus === 'COMPLETED' ? '已标记为「已看完」' : '已改回「在追」', 'success')
    } catch (e) {
      showToast(e instanceof ApiError ? e.message : '更新观看状态失败', 'error')
    }
  }

  async function loadExtraLines(silent = false) {
    if (!itemId || loadingExtra) return
    setLoadingExtra(true)
    try {
      const res = await api.post<{
        added: boolean
        addedEpisodes: number
        lineName: string | null
        message: string
        episodes: BrowseEpisodes
      }>(`/api/v1/catalog-items/${itemId}/extra-lines`, {})
      if (res.episodes) setData(res.episodes)
      if (!silent) {
        showToast(res.message || (res.added ? '已加载高清备用线路' : '暂无新增备用线路'), res.added ? 'success' : 'info')
      } else if (res.added && res.addedEpisodes > 0) {
        showToast(res.message || `备用高清线路已自动更新（新增 ${res.addedEpisodes} 集）`, 'success')
      }
      if (!silent && !hasBackupLine && res.added && res.lineName && res.episodes) {
        const addedLine = res.episodes.lines.find(l => l.name === res.lineName)
        const targetEp = addedLine?.episodes.find(e => e.episodeType === tab && e.ordinal === current?.ordinal)
          ?? addedLine?.episodes.find(e => e.episodeType === tab)
          ?? addedLine?.episodes[0]
        if (targetEp) {
          setLine(res.lineName)
          navigate(`/browse/${itemId}/${targetEp.id}`)
        }
      }
    } catch (e) {
      if (!silent) {
        showToast(e instanceof ApiError ? e.message : '加载备用线路失败', 'error')
      }
    } finally {
      setLoadingExtra(false)
    }
  }

  const lines = data?.lines ?? []
  const displayLines = lines.map((l, idx) => ({ key: l.name, label: formatAnimeLine(idx, l.name) }))
  const isBackupLineName = (name: string) => name === '7sefun_mp4' || name.startsWith('ext_')
  const hasBackupLine = lines.some(l => isBackupLineName(l.name))
  const maxMainOrd = (list: BrowseEpisode[]) => list
    .filter(e => e.episodeType !== 'EXTRA')
    .reduce((m, e) => Math.max(m, e.ordinal), 0)
  const primaryMaxOrd = lines
    .filter(l => !isBackupLineName(l.name))
    .reduce((m, l) => Math.max(m, maxMainOrd(l.episodes)), 0)
  const backupMaxOrd = lines
    .filter(l => isBackupLineName(l.name))
    .reduce((m, l) => Math.max(m, maxMainOrd(l.episodes)), 0)
  const backupLagging = hasBackupLine && primaryMaxOrd > backupMaxOrd

  // 当已挂载的高清备用线集数落后于主源时，首次进入静默自动追更一次
  useEffect(() => {
    if (!itemId || !backupLagging || loadingExtra) return
    if (autoRefreshedExtraRef.current === itemId) return
    autoRefreshedExtraRef.current = itemId
    void loadExtraLines(true)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [itemId, backupLagging])
  const activeLineLabel = displayLines.find(l => l.key === line)?.label ?? '国内线路 1'
  const lineAllEpisodes = lines.find(l => l.name === line)?.episodes ?? []
  const mainCount = lineAllEpisodes.filter(e => e.episodeType !== 'EXTRA').length
  const extraCount = lineAllEpisodes.filter(e => e.episodeType === 'EXTRA').length
  const episodes = lineAllEpisodes
    .filter(e => e.episodeType === tab)
    .sort((a, b) => a.ordinal - b.ordinal)
  const goto = (id: string) => navigate(`/browse/${itemId}/${id}`)

  if (error) return <main className="watch-page"><p className="error">{error}</p></main>
  if (!data) return <main className="watch-page page-center">加载中…</main>
  if (!current) return <main className="watch-page page-center">正在准备剧集…</main>

  return (
    <EpisodePlayerShell
      title={finalTitle}
      current={current}
      activeLineLabel={activeLineLabel}
      backLinkTo={`/catalog/${itemId}`}
      backLinkLabel="作品详情"
      notice={notice}
      status={status}
      resumeMs={resumeMs}
      resolving={resolving}
      failed={failed}
      onProgress={saveProgress}
      onResolve={() => void resolve(current.id)}
      lines={displayLines}
      activeLine={line}
      onSelectLine={target => {
        setLine(target)
        const targetLine = lines.find(l => l.name === target)
        const match = targetLine?.episodes.find(e => e.episodeType === tab && e.ordinal === current.ordinal)
          ?? targetLine?.episodes.find(e => e.episodeType === tab)
        if (match) goto(match.id)
      }}
      lineExtraAction={(!hasBackupLine || backupLagging) ? (
        <button
          type="button"
          className="watch-line-pill"
          disabled={loadingExtra}
          onClick={() => void loadExtraLines(false)}
          title={hasBackupLine ? '从备用高清源增量同步最新剧集' : '从备用高清源按需检索并加载 MP4 直连线路'}
        >
          {loadingExtra ? (hasBackupLine ? '同步备用线…' : '检索备用线…') : (hasBackupLine ? '↻ 更新高清线' : '+ 高清直连线')}
        </button>
      ) : null}
      hasExtra={lineAllEpisodes.some(e => e.episodeType === 'EXTRA')}
      mainCount={mainCount}
      extraCount={extraCount}
      tab={tab}
      onSelectTab={setTab}
      episodes={episodes}
      onSelectEpisode={goto}
      similar={similar}
      overview={overview}
      extraActions={
        <>
          <button
            type="button"
            className={'watch-fav-pill' + (favorited ? ' is-fav' : '')}
            onClick={() => void toggleFavorite()}
          >
            <HeartIcon size={14} filled={favorited} />
            {favorited ? '已追番' : '追番'}
          </button>
          <button
            type="button"
            className={'watch-dock-icon' + (favStatus === 'COMPLETED' ? ' is-done' : '')}
            title={favStatus === 'COMPLETED' ? '已看完（点击改回在追）' : '标记已看完'}
            aria-label={favStatus === 'COMPLETED' ? '已看完' : '标记已看完'}
            aria-pressed={favStatus === 'COMPLETED'}
            onClick={() => void toggleCompleted()}
          >
            <CheckCircleIcon size={15} />
          </button>
        </>
      }
    />
  )
}
