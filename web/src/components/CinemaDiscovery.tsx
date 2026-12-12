import { Link } from 'react-router-dom'
import type { CinemaSourcePublic, CinemaSourceStatus, TmdbGenre } from '../api'
import { useAuth } from '../auth'
import { detailPlayUrl, detailUrl, poster, type CinemaWork, type MediaType } from '../lib/cinema'
import CoverImage from './CoverImage'
import { PlayIcon } from './Icons'

export function CinemaSourcePicker({ sources, value, onChange }: {
  sources: CinemaSourcePublic[]; value: string; onChange: (source: string) => void
}) {
  return (
    <select className="cinema-select" aria-label="选择片源" value={value} onChange={e => onChange(e.target.value)}>
      {!value && <option disabled value="">请选择片源</option>}
      {sources.map(s => <option key={s.sourceKey} value={s.sourceKey}>{s.name}</option>)}
    </select>
  )
}

export function NoCinemaSources() {
  const { me } = useAuth()
  return (
    <p className="muted">本站尚未配置影视片源，暂时无法播放。
      {me?.role.toUpperCase() === 'ADMIN' && <Link to="/settings">前往设置</Link>}
    </p>
  )
}

export function SourceIssues({ statuses }: { statuses: CinemaSourceStatus[] }) {
  const failed = statuses.filter(s => s.status !== 'OK')
  if (!failed.length) return null
  return (
    <details className="cinema-issues muted">
      <summary>{failed.length === statuses.length ? '所有' : '部分'}片源暂未响应</summary>
      {failed.map(s => <div key={s.sourceKey}>{s.sourceName} · {s.status === 'TIMEOUT' ? '搜索超时' : '暂不可用'}</div>)}
    </details>
  )
}

export function CinemaError({ label, retry }: { label: string; retry: () => void }) {
  return <div className="cinema-alert" role="alert">{label}<button type="button" className="mini" onClick={retry}>重试</button></div>
}

export function CinemaPosterSkeleton({ count = 7 }: { count?: number }) {
  return (
    <div className="card-grid" role="status" aria-label="加载影片">
      {Array.from({ length: count }).map((_, i) => (
        <div key={i}>
          <div className="skeleton-box card-skeleton-cover" />
          <div className="skeleton-box card-skeleton-line" />
          <div className="skeleton-box card-skeleton-line short" />
        </div>
      ))}
    </div>
  )
}

function parseRating(item: CinemaWork): number | null {
  if (!('rate' in item) || !item.rate) return null
  const val = Number.parseFloat(item.rate)
  return Number.isFinite(val) && val > 0 ? val : null
}

function resolveGenres(item: CinemaWork, genres?: TmdbGenre[]): string[] {
  if (!('genreIds' in item) || !genres?.length) return []
  return item.genreIds
    .map(id => genres.find(g => g.id === id)?.name)
    .filter((name): name is string => Boolean(name))
}

/** 统一影视作品卡片：与全站 AnimePosterCard / 索引双栏横卡像素级一致。 */
export function CinemaCard({
  item, mediaType = 'movie', list, showSource, genres,
}: {
  item: CinemaWork
  mediaType?: MediaType
  list?: boolean
  showSource?: boolean
  genres?: TmdbGenre[]
}) {
  const direct = 'vodId' in item
  const rating = parseRating(item)
  const genreNames = resolveGenres(item, genres)
  const coverSrc = poster(item)

  const href = detailUrl(item, mediaType)
  const play = detailPlayUrl(item, mediaType)

  if (list) {
    const subtitle = 'originalTitle' in item && item.originalTitle && item.originalTitle !== item.title
      ? item.originalTitle
      : ''
    return (
      <article className="index-list-card card">
        <Link to={href} className="index-list-poster" aria-label={`查看 ${item.title}`}>
          <CoverImage src={coverSrc} alt={item.title} />
        </Link>
        <div className="index-list-body">
          <Link to={href} className="index-list-title">{item.title}</Link>
          <div className="index-list-meta muted tabular-nums">
            {rating !== null && <span className="chip">★ {rating.toFixed(1)}</span>}
            {'year' in item && item.year && <span className="chip ghost">{item.year}</span>}
            {direct && showSource && item.sourceName && <span className="chip ghost">{item.sourceName}</span>}
            {direct && item.typeName && <span className="chip ghost">{item.typeName}</span>}
            {direct && item.remarks && <span>{item.remarks}</span>}
            {'episodesInfo' in item && item.episodesInfo && <span>{item.episodesInfo}</span>}
            {genreNames.slice(0, 2).map(name => <span key={name} className="chip ghost">{name}</span>)}
          </div>
          {'overview' in item && item.overview ? (
            <p className="muted clamp cinema-list-desc">{item.overview}</p>
          ) : subtitle ? (
            <p className="muted clamp cinema-list-desc">{subtitle}</p>
          ) : null}
          <div className="row-inline" style={{ marginTop: 'auto' }}>
            <Link className="btn mini space-btn-cinema" to={play}>播放</Link>
            <Link className="btn mini ghost" to={href}>详情</Link>
          </div>
        </div>
      </article>
    )
  }

  const topLeft = direct
    ? (item.typeName || undefined)
    : ('isNew' in item && item.isNew ? '新片' : mediaType === 'tv' ? '剧集' : '电影')
  const bottomRight = direct
    ? (item.remarks || (item.episodeCount > 0 ? `${item.episodeCount} 集` : null))
    : ('year' in item && item.year ? item.year : ('episodesInfo' in item && item.episodesInfo ? item.episodesInfo : null))
  const metaLeft = direct
    ? (showSource ? item.sourceName : (item.area || item.year || '影视'))
    : (genreNames[0] || ('year' in item && item.year) || ('episodesInfo' in item && item.episodesInfo) || '影视')
  const metaTag = direct
    ? (showSource ? (item.year || item.area || undefined) : (item.year && item.area ? item.year : undefined))
    : (genreNames[1] || (genreNames[0] && 'year' in item && item.year ? item.year : undefined))

  return (
    <article className="anime-poster-card cinema-poster-card">
      <div className="apc-poster">
        <Link to={href} className="apc-poster-link" aria-label={`查看 ${item.title}`}>
          <CoverImage src={coverSrc} alt={item.title} />
          {topLeft && <span className="apc-slot">{topLeft}</span>}
          {rating !== null && <span className="apc-score tabular-nums">★ {rating.toFixed(1)}</span>}
          {bottomRight && (
            <span className="apc-bottom">
              <span className="apc-bottom-left" />
              <span className="apc-bottom-right tabular-nums">{bottomRight}</span>
            </span>
          )}
        </Link>
        <div className="apc-actions">
          <Link to={play} className="apc-play" aria-label={`播放 ${item.title}`} title={direct ? '立即播放' : '选集播放'}>
            <PlayIcon size={22} />
          </Link>
        </div>
      </div>

      <div className="apc-caption">
        <h3 title={item.title}><Link to={href}>{item.title}</Link></h3>
        <div className="apc-meta">
          <span className="apc-meta-left" title={metaLeft}>{metaLeft}</span>
          {metaTag && <span className="apc-genre" title={metaTag}>{metaTag}</span>}
        </div>
      </div>
    </article>
  )
}
