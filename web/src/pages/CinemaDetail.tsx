import { Search } from 'lucide-react'
import { useEffect, useState, type ReactNode } from 'react'
import { Link, useLocation, useSearchParams } from 'react-router-dom'
import {
  api, ApiError, cinemaApi, type CinemaSearchHit, type CinemaVodDetail, type TmdbDetail,
} from '../api'
import { useAuth } from '../auth'
import { CinemaCard, CinemaError, NoCinemaSources, SourceIssues } from '../components/CinemaDiscovery'
import CoverImage from '../components/CoverImage'
import { CalendarIcon, CheckCircleIcon, FilmIcon, HeartIcon, LayersIcon, PlayIcon, StarIcon } from '../components/Icons'
import { useToast } from '../components/Toast'
import { pageTitle } from '../lib/brand'
import { playUrl, useCinemaRequest, useCinemaSearchStream, workKey, type MediaType } from '../lib/cinema'
import { latestProgress } from '../lib/cinemaProgress'

const EP_CHUNK = 30
const DENSE_THRESHOLD = 36
const INDEX = '/index?kind=cinema'
const ANCHORS = [['overview', '总览介绍'], ['synopsis', '剧情简介'], ['episodes', '选集播放'], ['similar', '相似推荐']]

type Entry =
  | { provider: 'tmdb'; type: MediaType; id: number }
  | { provider: 'douban'; type: MediaType; title: string; rate: string; cover: string }
  | { provider: 'source'; source: string; id: string }

function parseEntry(params: URLSearchParams): Entry | null {
  const id = params.get('id')?.trim()
  if (!id || ['id', 'provider', 'source', 'type'].some(key => params.getAll(key).length > 1)) return null
  const rawSource = params.get('source')
  if (rawSource !== null) {
    const source = rawSource.trim().toLowerCase()
    if (params.has('provider') || !/^[a-z0-9][a-z0-9_-]{0,63}$/.test(source)
      || id.length > 64 || /[/\\]/.test(id) || id === '.' || id === '..') return null
    return { provider: 'source', source, id }
  }
  const type = params.get('type')
  if ((type !== 'movie' && type !== 'tv') || !/^[1-9]\d*$/.test(id)) return null
  const provider = params.get('provider')
  if (provider === 'tmdb' && Number.isSafeInteger(Number(id))) return { provider, type, id: Number(id) }
  const title = params.get('title')?.trim()
  if (provider !== 'douban' || !title) return null
  // 分享链接只接受本站的豆瓣海报代理，不能从查询参数加载任意外部图片。
  const cover = params.get('cover') ?? ''
  const rate = params.get('rate') ?? ''
  return {
    provider, type, title,
    cover: cover.startsWith('/api/v1/cinema/douban-poster?url=') ? cover : '',
    rate: Number(rate) > 0 && Number(rate) <= 10 ? Number(rate).toFixed(1) : '',
  }
}

export default function CinemaDetail() {
  const [params] = useSearchParams()
  const entry = parseEntry(params)
  return (
    <main className="watch-page is-cinema">
      {entry ? <LoadDetail key={params.toString()} entry={entry} /> : (
        <DetailError message="影片链接缺少片名、类型或有效编号，请从影视页重新选择。" />
      )}
    </main>
  )
}

function DetailError({ message, retry }: { message: string; retry?: () => void }) {
  useEffect(() => { document.title = pageTitle('影片详情') }, [])
  return (
    <div className="card">
      {retry ? <CinemaError label={message} retry={retry} /> : <p role="alert">{message}</p>}
      <Link to="/cinema" className="btn mini space-btn-cinema">返回影视</Link>
    </div>
  )
}

function LoadDetail({ entry }: { entry: Entry }) {
  const request = useCinemaRequest(entry.provider === 'douban' ? null : entry.provider,
    async () => {
      if (entry.provider === 'tmdb') return cinemaApi.tmdbDetail(entry.type, entry.id)
      if (entry.provider === 'source') return cinemaApi.detail(entry.source, entry.id)
      return entry
    })
  const data = request.data
  const title = entry.provider === 'douban' ? entry.title : data?.title
  useEffect(() => { document.title = pageTitle(title || '影片详情') }, [title])
  if (request.loading) return <p role="status">正在加载影片详情…</p>
  if (!title) {
    const error = request.error
    const message = error instanceof ApiError && error.code === 'TMDB_NOT_CONFIGURED'
      ? '本站尚未启用 TMDB 片库。' : error instanceof ApiError ? error.message : '暂时无法加载影片详情。'
    return <DetailError message={message} retry={request.retry} />
  }
  return <DetailContent entry={entry} title={title} tmdb={data && 'tmdbId' in data ? data : undefined}
                        initial={data && 'vodId' in data ? data : undefined} />
}

type Source = CinemaVodDetail | CinemaSearchHit

function useSourceSelection(title: string, initial?: CinemaVodDetail) {
  const [query, setQuery] = useState(title)
  const [manual, setManual] = useState<Source>()
  const search = useCinemaSearchStream(query)
  const choices = new Map<string, Source>()
  if (initial) choices.set(workKey(initial), initial)
  for (const hit of search.arrivals) {
    if (!choices.has(workKey(hit))) choices.set(workKey(hit), hit)
  }
  if (manual) choices.set(workKey(manual), manual)
  // 从只追加的到达序列取首选和第一次升级，后续同分、测速或优先级变化不会切走当前选集。
  const first = search.arrivals.find(hit => hit.matchScore > 0)
  const upgrade = first && !(first.matchScore === 3 && first.hasM3u8)
    ? search.arrivals.find(hit => hit.matchScore > first.matchScore
      || (hit.matchScore === 3 && hit.hasM3u8 && !first.hasM3u8))
    : undefined
  const selected = manual ?? initial ?? upgrade ?? first
  const key = selected ? workKey(selected) : null
  const detail = useCinemaRequest(selected && selected !== initial ? key : null,
    () => cinemaApi.detail(selected!.sourceKey, selected!.vodId))
  const current = selected === initial ? initial : detail.data
  const [line, setLineIndex] = useState<number>()
  function choose(item: Source) {
    setManual(item)
    setLineIndex(undefined)
  }
  function setLine(index: number) {
    setManual(selected)
    setLineIndex(index)
  }
  function find(keyword: string) {
    const next = keyword.trim()
    if (!next) return
    if (query === next) search.retry()
    else setQuery(next)
  }
  return { query, find, search, choices: [...choices.values()], choose, selected, key, detail, current, line, setLine }
}

type FavoriteStatus = 'WATCHING' | 'COMPLETED' | 'none'
interface Favorite {
  cinemaSourceKey: string
  cinemaVodId: string
  status: FavoriteStatus
}

function useViewingState(selected?: Source) {
  const { me } = useAuth()
  const { showToast } = useToast()
  const key = selected ? workKey(selected) : ''
  const scopedKey = me && key ? `${me.id}:${key}` : ''
  const favorites = useCinemaRequest(me?.id ?? null, () => api.get<Favorite[]>('/api/v1/me/favorites?type=cinema'))
  const progress = useCinemaRequest(scopedKey || null,
    () => cinemaApi.getProgressItem(selected!.sourceKey, selected!.vodId))
  const saved = selected ? latestProgress(selected.sourceKey, selected.vodId, progress.data) : null
  const [changes, setChanges] = useState<Record<string, FavoriteStatus>>({})
  const [busy, setBusy] = useState(false)
  const status = (scopedKey ? changes[scopedKey] : undefined) ?? favorites.data?.find(f =>
    f.cinemaSourceKey === selected?.sourceKey && f.cinemaVodId === selected?.vodId)?.status ?? 'none'

  async function toggle(completion: boolean) {
    if (!me) return showToast('请先登录后再收藏或标记观看状态。', 'info')
    if (!selected) return showToast('请先选择片源。', 'info')
    if (busy || favorites.loading) return
    if (favorites.failed) {
      favorites.retry()
      return showToast('正在重新读取收藏状态，请稍后再试。', 'info')
    }
    const { sourceKey, vodId, title, cover } = selected
    const next = completion ? (status === 'COMPLETED' ? 'WATCHING' : 'COMPLETED')
      : (status === 'none' ? 'WATCHING' : 'none')
    setBusy(true)
    try {
      if (next === 'none') await cinemaApi.removeFavorite(sourceKey, vodId)
      else if (completion) await cinemaApi.setFavoriteStatus(sourceKey, vodId, next, title, cover)
      else await cinemaApi.addFavorite(sourceKey, vodId, title, cover)
      // 写入期间即使用户切换了片源或账号，结果也只更新原账号对应条目。
      setChanges(prev => ({ ...prev, [scopedKey]: next }))
      showToast(next === 'none' ? '已取消收藏' : next === 'COMPLETED' ? '已标记为已看完' : completion ? '已改回在看' : '已收藏', 'success')
    } catch (error) {
      showToast(error instanceof ApiError ? error.message : '更新收藏状态失败。', 'error')
    } finally {
      setBusy(false)
    }
  }
  return { status, toggle, busy: busy || favorites.loading, saved, loggedIn: !!me, progressFailed: progress.failed }
}

function SectionTitle({ children, extra }: { children: ReactNode; extra?: ReactNode }) {
  return (
    <div className="detail-sec-head">
      <h2 className="detail-sec-title"><span className="detail-sec-bar" aria-hidden="true" />{children}</h2>
      {extra}
    </div>
  )
}

function Kpi({ tone, icon, value, label }: { tone: string; icon: ReactNode; value: string; label: string }) {
  return (
    <div className="detail-kpi-item">
      <span className={'detail-kpi-icon is-' + tone}>{icon}</span>
      <div className="detail-kpi-body">
        <span className="detail-kpi-val tabular-nums" title={value}>{value || '—'}</span>
        <span className="detail-kpi-lbl">{label}</span>
      </div>
    </div>
  )
}

// 片源接口只提供分类名和线路，优先识别明确分类，避免把「剧情片」「喜剧片」当成剧集。
function sourceType(item?: CinemaVodDetail): MediaType {
  const category = item?.typeName ?? ''
  if (/电影|片$/.test(category)) return 'movie'
  if (/剧|连续|综艺|动漫/.test(category)) return 'tv'
  return (item?.playLines[0]?.episodes.length ?? 0) > 1 ? 'tv' : 'movie'
}

function DetailContent({ entry, title, tmdb, initial }: {
  entry: Entry; title: string; tmdb?: TmdbDetail; initial?: CinemaVodDetail
}) {
  const { hash, search, key: navigationKey } = useLocation()
  const sources = useSourceSelection(title, initial)
  const { current, selected } = sources
  const viewer = useViewingState(selected)
  const { saved, status: favorite } = viewer
  const lines = current?.playLines ?? []
  const line = sources.line ?? (saved && lines[saved.lineIndex] ? saved.lineIndex : 0)
  const episodes = lines[line]?.episodes ?? []
  const resume = saved && episodes.find(ep => ep.ordinal === saved.ordinal)
  const tmdbRef = entry.provider === 'tmdb' ? { type: entry.type, id: entry.id } : null
  const play = current && episodes.length
    ? playUrl(current, sources.line ?? (resume ? line : undefined), resume?.ordinal, tmdbRef)
    : ''
  const douban = entry.provider === 'douban' ? entry : undefined
  // 近似匹配和改词搜索可供播放，但不能用另一部影片的演职员覆盖当前作品。
  const exact = selected && 'matchScore' in selected && selected.matchScore === 3 && sources.query === title
  const sameYear = !tmdb?.year || !current?.year || tmdb.year === current.year
  const info = initial ?? (exact && sameYear ? current : undefined)
  const type = entry.provider === 'source' ? sourceType(initial) : entry.type
  const tv = type === 'tv'
  const kind = tv ? '剧集' : '电影'
  const index = INDEX + (entry.provider === 'source' ? '&channel=latest&source=' + entry.source : '&channel=' + entry.provider + '&type=' + type)
  const cover = tmdb?.coverProxyUrl || douban?.cover || info?.cover
  const rate = tmdb?.rate || douban?.rate || ''
  const original = tmdb?.originalTitle || info?.subTitle || ''
  const subtitle = [original !== title && original, tmdb?.tagline].filter(Boolean).join(' · ')
  const area = tmdb?.countries.join(' / ') || info?.area
  const date = tmdb?.releaseDate || info?.year || ''
  const year = tmdb?.year || info?.year
  const status = tmdb?.status || info?.remarks
  const director = tmdb?.directors.join(' / ') || info?.director
  const cast = tmdb?.cast.join(' / ') || info?.actors
  const runtime = tmdb?.runtimeMinutes ? tmdb.runtimeMinutes + ' 分钟' : ''
  const episodeCount = tmdb?.episodeCount || info?.playLines[0]?.episodes.length
  const length = tv ? [tmdb?.seasonCount && tmdb.seasonCount + ' 季', episodeCount && episodeCount + ' 集'].filter(Boolean).join(' ') : runtime
  const similar = tmdb?.recommendations ?? []
  const count = new Set(sources.choices.filter(s => !('matchScore' in s) || s.matchScore > 0 || s === selected).map(s => s.sourceKey)).size
  const availability = current ? `${current.sourceName} · ${lines.length} 条线路`
    : sources.detail.loading || sources.search.streaming ? '正在查找片源…' : selected ? '片源暂不可用' : '暂未选定片源'
  const facts = [
    ['类型', [kind, tmdb?.genres.map(g => g.name).join(' / ') || (info?.typeName !== kind && info?.typeName)].filter(Boolean).join(' · ')],
    ['状态', status], [tv ? '首播时间' : '上映时间', date], ['地区', area], ['导演', director], ['主演', cast],
    [tv ? '季 / 集数' : '片长', tv && runtime ? [length, '每集 ' + runtime].filter(Boolean).join(' · ') : length],
    ['当前片源', availability],
  ]
  const active = ANCHORS.find(([id]) => '#' + id === hash)?.[0] ?? 'overview'
  useEffect(() => {
    if (!hash) window.scrollTo(0, 0)
    else document.getElementById(active)?.scrollIntoView({
      behavior: window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 'instant' : 'smooth',
    })
  }, [hash, active, navigationKey])

  return (
    <>
      <div className="detail-crumb-row">
        <nav className="breadcrumb" aria-label="面包屑">
          <Link to="/cinema">影视</Link><span>/</span>
          <Link to={INDEX}>影视索引</Link><span>/</span>
          <Link to={index}>{kind}</Link><span>/</span>
          <span className="breadcrumb-cur">{title}</span>
        </nav>
      </div>
      <div className="detail-anchor-bar">
        {ANCHORS.map(([id, label]) => id === 'similar' && !similar.length ? null : (
          <Link key={id} to={search + '#' + id} className={'mini btn ' + (active === id ? 'active-anchor' : 'ghost')}>
            {label}
          </Link>
        ))}
      </div>

      <section id="overview" className="detail-overview-grid">
        <div className="detail-left-col">
          <div className="detail-poster-card">
            <CoverImage src={cover} alt={title} loading="eager" fetchPriority="high" />
            <div className="dpc-top-left">
              {year && <span className="dpc-pill tabular-nums">{year}</span>}
              <span className="dpc-pill">{status || kind}</span>
            </div>
            {rate && <span className="dpc-top-right">★ {rate}</span>}
            <div className="dpc-bottom">
              <div className="dpc-bottom-meta">
                <span className="dpc-bottom-k">{tv ? '剧集信息' : '影片信息'}</span>
                <span className="dpc-bottom-v">{length || info?.remarks || kind}</span>
              </div>
              {lines.length > 0 && <span className="dpc-bottom-chip tabular-nums">{lines.length} 条线路</span>}
            </div>
          </div>
        </div>
        <div className="detail-right-col">
          <div className="detail-identity">
            <div className="detail-micro-row">
              {status && <span className="detail-micro-pill is-rose">{status}</span>}
              <span className="detail-micro-pill">{kind}</span>
              {area && <span className="detail-micro-pill">{area}</span>}
              {favorite === 'COMPLETED' && <span className="tag pub">✓ 已看完</span>}
            </div>
            <h1>{title}</h1>
            {subtitle && <p className="detail-subtitle">{subtitle}</p>}
            {!!tmdb?.genres.length && (
              <div className="explore-tags" style={{ marginTop: 2 }}>
                {tmdb.genres.map(g => (
                  <Link key={g.id} className="explore-tag-pill" to={`${INDEX}&channel=tmdb&feed=discover&genre=${g.id}&type=${type}`}>#{g.name}</Link>
                ))}
              </div>
            )}
          </div>
          <div className="detail-action-card">
            <div className="detail-action-status">
              <div className="detail-action-status-main">
                <span className="detail-action-dot" aria-hidden="true" />
                <span>{selected && selected.title !== title ? selected.title : current?.remarks || length || kind}</span>
              </div>
              <span className="detail-action-status-sub">{availability}</span>
            </div>
            <div className="detail-action-btns">
              <Link className="detail-cta-primary" to={play || search + '#episodes'}>
                <PlayIcon size={16} />{resume ? `继续播放（第 ${resume.ordinal} 集）` : '立即前往播放'}
              </Link>
              <button type="button" className={'detail-cta-fav' + (favorite !== 'none' ? ' active' : '')}
                      disabled={viewer.busy} onClick={() => void viewer.toggle(false)}>
                <HeartIcon size={16} filled={favorite !== 'none'} />{favorite !== 'none' ? '已收藏' : '收藏'}
              </button>
              <button type="button" className={'detail-cta-circle' + (favorite === 'COMPLETED' ? ' active' : '')}
                      title={favorite === 'COMPLETED' ? '改回在看' : '标记已看完'}
                      aria-label={favorite === 'COMPLETED' ? '改回在看' : '标记已看完'}
                      aria-pressed={favorite === 'COMPLETED'}
                      disabled={viewer.busy} onClick={() => void viewer.toggle(true)}>
                <CheckCircleIcon size={19} />
              </button>
            </div>
          </div>
          <div className="detail-kpi-card">
            <Kpi tone="cyan" icon={<FilmIcon size={20} />} value={length} label={tv ? '季 / 集数' : '片长'} />
            <Kpi tone="rose" icon={<StarIcon size={19} />} value={rate}
                 label={tmdb ? 'TMDB 评分' + (tmdb.voteCount ? ` · ${tmdb.voteCount} 人` : '') : douban ? '豆瓣评分' : '评分'} />
            <Kpi tone="slate" icon={<LayersIcon size={19} />} value={count ? `${count} 个 / ${lines.length} 条` : ''} label="片源 / 当前线路" />
            <Kpi tone="amber" icon={<CalendarIcon size={19} />} value={date} label={tv ? '首播时间' : '上映时间'} />
          </div>
          <div className="detail-footprint-bar">
            <div className="detail-footprint-left">
              <span className="detail-footprint-title">我的观影足迹</span>
              <span className="detail-footprint-sub">
                {favorite === 'COMPLETED' ? '已标记为「已看完」' : saved ? `上次看到第 ${saved.ordinal} 集`
                  : viewer.loggedIn ? '观看进度会同步到个人空间' : '观看进度保存在此浏览器，登录后可跨设备续播'}
                {viewer.progressFailed && ' · 暂时无法读取云端进度'}
              </span>
            </div>
            <Link to={search + '#episodes'} className="detail-footprint-link">查看片源与选集 →</Link>
          </div>
        </div>
      </section>

      <section id="synopsis" className="detail-synopsis-grid">
        <div>
          <SectionTitle>剧情简介</SectionTitle>
          <div className="detail-synopsis-card">
            <p className="detail-synopsis-text">{tmdb?.overview || info?.summary || '暂无剧情简介。'}</p>
            {director && <p className="cinema-credit"><strong>导演</strong>　{director}</p>}
            {cast && <p className="cinema-credit"><strong>主演</strong>　{cast}</p>}
          </div>
        </div>
        <div>
          <SectionTitle>作品资料</SectionTitle>
          <div className="detail-facts-card">
            <dl className="detail-facts-dl">
              {facts.map(([label, value]) => (
                <div className="detail-facts-row" key={label}><dt>{label}</dt><dd>{value || '—'}</dd></div>
              ))}
            </dl>
          </div>
        </div>
      </section>

      <section id="episodes" style={{ marginTop: 32 }}>
        <SectionTitle extra={
          <span className="detail-ep-count">
            {sources.search.streaming
              ? (sources.search.totalSources ? `匹配中 ${sources.search.completedSources}/${sources.search.totalSources}…` : '匹配中…')
              : sources.search.failed && !count ? '匹配失败' : `共 ${count} 个片源`}
          </span>
        }>选集播放</SectionTitle>
        <div className="detail-ep-panel">
          <EpisodeSection
            sources={sources}
            current={current}
            line={line}
            watched={saved?.ordinal}
            title={title}
            original={original}
            tmdbRef={tmdbRef}
          />
        </div>
      </section>

      {similar.length > 0 && (
        <section id="similar" style={{ marginTop: 32 }}>
          <SectionTitle extra={<Link to={index} className="detail-footprint-link">浏览更多 →</Link>}>相似推荐</SectionTitle>
          <div className="card-grid">
            {similar.map(item => <CinemaCard key={workKey(item)} item={item} mediaType={type} genres={tmdb?.genres} />)}
          </div>
        </section>
      )}
    </>
  )
}

function formatSourceOption(item: { sourceName: string; title: string; year?: string; remarks?: string }, title: string): string {
  const parts = [
    item.sourceName,
    item.title !== title ? item.title : '',
    item.title !== title && item.year ? item.year : '',
    item.remarks,
  ].filter(Boolean)
  return parts.join(' · ')
}

function EpisodeSection({ sources, current, line, watched, title, original, tmdbRef }: {
  sources: ReturnType<typeof useSourceSelection>
  current?: CinemaVodDetail
  line: number
  watched?: number
  title: string
  original: string
  tmdbRef: { type: MediaType; id: number } | null
}) {
  const { search, choices, choose, query, find, key, setLine } = sources
  const [searchOpen, setSearchOpen] = useState(false)
  const [reverse, setReverse] = useState(false)
  const [chunk, setChunk] = useState<number>()
  const [denseOverride, setDenseOverride] = useState<boolean | null>(null)

  const finished = search.done && !search.interrupted
  const noSources = finished && !search.totalSources
  const noHits = finished && !search.items.length && !choices.length
  const exact = search.items.some(item => item.matchScore === 3)
  const showSearchBar = !noSources && (searchOpen || noHits)

  const playLines = current?.playLines ?? []
  const activeLineObj = playLines[line] ?? playLines[0]
  const raw = activeLineObj?.episodes ?? []
  const episodes = reverse ? [...raw].reverse() : raw
  const last = episodes.findIndex(ep => ep.ordinal === watched)
  const chunks = Math.ceil(episodes.length / EP_CHUNK)
  const page = Math.min(chunk ?? Math.max(0, Math.floor(last / EP_CHUNK)), Math.max(0, chunks - 1))
  const visible = episodes.slice(page * EP_CHUNK, (page + 1) * EP_CHUNK)
  const isDense = denseOverride ?? (episodes.length > DENSE_THRESHOLD)
  const activeLineLabel = activeLineObj?.name || `线路 ${line + 1}`

  return (
    <>
      <div className="detail-ep-toolbar">
        <div className="detail-ep-toolbar-left">
          {choices.length > 0 && (
            <select
              className="cinema-select cinema-source-select"
              aria-label="切换片源"
              value={key ?? ''}
              onChange={e => {
                const picked = choices.find(c => workKey(c) === e.target.value)
                if (picked) {
                  choose(picked)
                  setChunk(0)
                }
              }}
            >
              {!key && <option value="" disabled>请选择片源</option>}
              {choices.map(item => (
                <option key={workKey(item)} value={workKey(item)}>
                  {formatSourceOption(item, title)}
                </option>
              ))}
            </select>
          )}
          {playLines.length > 1 && (
            <div className="detail-ep-seg" role="tablist" aria-label="播放线路切换">
              {playLines.map((item, index) => (
                <button
                  type="button"
                  role="tab"
                  key={index}
                  aria-selected={index === line}
                  className={'detail-ep-seg-btn' + (index === line ? ' active' : '')}
                  onClick={() => { setLine(index); setChunk(0) }}
                >
                  {item.name || `线路 ${index + 1}`}
                </button>
              ))}
            </div>
          )}
          {current && <span className="detail-ep-count">共 {episodes.length} 集</span>}
        </div>

        <div className="detail-ep-toolbar-right">
          {!noSources && (
            <button
              type="button"
              className={'mini ghost cinema-recheck-btn' + (showSearchBar ? ' is-open' : '')}
              aria-expanded={showSearchBar}
              onClick={() => setSearchOpen(v => !v)}
            >
              <Search size={13} />
              {showSearchBar && !noHits ? '收起搜索' : '换词重搜'}
            </button>
          )}
          {episodes.length > 0 && (
            <div className="detail-ep-seg" role="group" aria-label="选集显示密度">
              <button
                type="button"
                className={'detail-ep-seg-btn' + (!isDense ? ' active' : '')}
                onClick={() => setDenseOverride(false)}
              >
                卡片
              </button>
              <button
                type="button"
                className={'detail-ep-seg-btn' + (isDense ? ' active' : '')}
                onClick={() => setDenseOverride(true)}
              >
                紧凑
              </button>
            </div>
          )}
          {episodes.length > 1 && (
            <button
              type="button"
              className="mini ghost"
              aria-pressed={reverse}
              onClick={() => { setReverse(!reverse); setChunk(0) }}
            >
              {reverse ? '倒序 ↓' : '正序 ↑'}
            </button>
          )}
        </div>
      </div>

      {showSearchBar && (
        <div className="cinema-recheck-bar">
          <form
            key={query}
            className="cinema-retry"
            onSubmit={event => {
              event.preventDefault()
              find(String(new FormData(event.currentTarget).get('keyword') ?? ''))
            }}
          >
            <input
              name="keyword"
              className="search"
              aria-label="片源搜索关键词"
              placeholder="输入片名或别名重新搜索片源…"
              maxLength={100}
              defaultValue={query}
              required
            />
            <button className="mini pill space-btn-cinema" type="submit">搜索</button>
            {original && original !== title && original !== query && (
              <button className="mini ghost" type="button" onClick={() => find(original)}>用原名</button>
            )}
            {query !== title && (
              <button className="mini ghost" type="button" onClick={() => find(title)}>恢复片名</button>
            )}
          </form>
        </div>
      )}

      {search.failed && (
        <CinemaError label={query.length > 100 ? '关键词不能超过 100 个字符。' : '暂时无法搜索片源。'} retry={search.retry} />
      )}
      {search.interrupted && !search.failed && <CinemaError label="匹配中断，已保留收到的片源。" retry={search.retry} />}
      {noSources && <NoCinemaSources />}
      {finished && !noSources && !search.items.length && (
        <>
          <p className="muted" style={{ margin: '0 0 10px' }}>
            {choices.length ? `未找到「${query}」的其他片源。` : `未找到「${query}」的可用片源，可尝试上方更换关键词。`}
          </p>
          <SourceIssues statuses={search.sourceStatuses} />
        </>
      )}
      {finished && search.items.length > 0 && !exact && (
        <p className="muted cinema-approx-hint">
          {sources.selected
            ? '当前为近似匹配片源，若不符可点击右上角「换词重搜」。'
            : '未找到完全同名片源，可从上方列表手动选择近似结果或点击右上角「换词重搜」。'}
        </p>
      )}
      {sources.detail.loading && <p className="muted" role="status">正在加载选集…</p>}
      {sources.detail.failed && <CinemaError label="加载线路失败，请重试或切换片源。" retry={sources.detail.retry} />}

      {current && !playLines.length && (
        <p className="muted">该片源暂无播放线路，请切换其他片源。</p>
      )}

      {current && chunks > 1 && (
        <div className="detail-ep-chunks">
          {Array.from({ length: chunks }, (_, index) => (
            <button
              key={index}
              type="button"
              aria-pressed={index === page}
              className={'mini tabular-nums ' + (index === page ? 'space-btn-cinema' : 'ghost')}
              onClick={() => setChunk(index)}
            >
              {String(episodes[index * EP_CHUNK].ordinal).padStart(2, '0')}–
              {String(episodes[Math.min(episodes.length, (index + 1) * EP_CHUNK) - 1].ordinal).padStart(2, '0')}
            </button>
          ))}
        </div>
      )}

      {current && visible.length > 0 && (
        <div className={'detail-ep-grid' + (isDense ? ' is-dense' : '')}>
          {visible.map(ep => {
            const isWatched = watched === ep.ordinal
            const heading = ep.title || `第 ${String(ep.ordinal).padStart(2, '0')} 集`
            return (
              <Link
                key={ep.ordinal}
                className={'detail-ep-card' + (isWatched ? ' is-watched' : '')}
                to={playUrl(current, line, ep.ordinal, tmdbRef)}
                title={heading}
              >
                <div className="detail-ep-badge">
                  <span className="detail-ep-no">{String(ep.ordinal).padStart(2, '0')}</span>
                  <span className="detail-ep-play" aria-hidden="true">
                    <PlayIcon size={isDense ? 14 : 18} />
                  </span>
                </div>
                <div className="detail-ep-body">
                  <span className="detail-ep-title">{heading}</span>
                  <span className="detail-ep-sub">{current.sourceName} · {activeLineLabel}</span>
                </div>
                <div className="detail-ep-right">
                  {isWatched && <span className="detail-ep-tag is-watched">上次看到</span>}
                  <span className="detail-ep-go" aria-hidden="true">播放 →</span>
                </div>
              </Link>
            )
          })}
        </div>
      )}
      {current && playLines.length > 0 && !episodes.length && (
        <p className="muted">当前线路暂无剧集。</p>
      )}
    </>
  )
}
