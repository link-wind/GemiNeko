import { useEffect, useState } from 'react'
import { Link, Navigate, useNavigate, useSearchParams } from 'react-router-dom'
import { cinemaApi, type CinemaCapabilities, type TmdbGenre } from '../api'
import {
  CinemaCard,
  CinemaError,
  CinemaPosterSkeleton,
  NoCinemaSources,
  SourceIssues,
} from '../components/CinemaDiscovery'
import CoverImage from '../components/CoverImage'
import { InfoIcon, PlayIcon } from '../components/Icons'
import CarouselRail from '../components/ui/CarouselRail'
import SegmentedTabs, { type SegmentedTabItem } from '../components/ui/SegmentedTabs'
import {
  detailUrl,
  detailPlayUrl,
  poster,
  useCinemaRequest,
  useCinemaSearchStream,
  useCinemaSources,
  workKey,
  type CinemaWork,
  type MediaType,
} from '../lib/cinema'

type HeroSlide = { item: CinemaWork; type: MediaType }
type CinemaRankTab = 'trending' | 'top_rated' | 'douban'

const FALLBACK_DOUBAN_TAGS = ['热门', '最新', '豆瓣高分', '冷门佳片', '华语', '欧美', '韩国', '日本']
const LATEST_TARGET_COUNT = 14
const LATEST_AGG_SOURCE_COUNT = 4
const LATEST_FALLBACK_MAX_PAGES = 4
const EXCLUDED_LATEST_TYPE_RE = /综艺|动漫|动画|番剧|漫剧|短剧|爽剧|短片|预告|解说|伦理|理论|写真|擦边|福利|里番|少儿|体育|赛事|演唱会|AI/i
const MOVIE_OR_TV_TYPE_RE = /(电影|电视剧|连续剧|剧集|片$|剧$)/

function isMovieOrTvType(typeName?: string | null): boolean {
  const name = (typeName ?? '').trim()
  if (!name || EXCLUDED_LATEST_TYPE_RE.test(name)) return false
  return MOVIE_OR_TV_TYPE_RE.test(name)
}

function normalizeVodTitle(title: string): string {
  return title
    .toLowerCase()
    .replace(/[\s\p{P}\p{S}]+/gu, '')
    .trim()
}

/** 影视主页（与番剧首页 / 漫画首页统一骨架：高清 Hero + 缩略图托盘 → 70/30 精选推荐+多榜侧栏 → 专题横滑 → 最近更新 → 热门题材探索）。 */
export default function Cinema() {
  const [params] = useSearchParams()
  const query = params.get('q')?.trim()
  const channel = params.get('channel')
  if (!query && (channel === 'tmdb' || channel === 'douban' || channel === 'latest')) {
    const next = new URLSearchParams(params)
    next.set('kind', 'cinema')
    return <Navigate replace to={'/index?' + next} />
  }
  return (
    <main className="home-page is-cinema">
      {query ? <SearchResults key={query} query={query} /> : <Discovery />}
    </main>
  )
}

function SearchResults({ query }: { query: string }) {
  const navigate = useNavigate()
  const [source, setSource] = useState('')
  const search = useCinemaSearchStream(query)
  const { items, sourceStatuses, streaming, completedSources, totalSources } = search
  const hits = source ? items.filter(hit => hit.sourceKey === source) : items
  function retry() {
    setSource('')
    search.retry()
  }
  return (
    <section>
      <div className="section-head">
        <h2>
          搜索结果：「{query}」
          {streaming && (
            <span className="muted" style={{ fontSize: 13, fontWeight: 400, marginLeft: 8 }}>
              搜索中{totalSources > 0 && ` ${completedSources}/${totalSources}`}…
            </span>
          )}
        </h2>
        <div className="row-inline">
          {items.length > 0 && (
            <select className="cinema-select" aria-label="筛选搜索片源" value={source} onChange={e => setSource(e.target.value)}>
              <option value="">全部结果（{items.length}）</option>
              {sourceStatuses.filter(s => s.hitCount > 0).map(s => (
                <option key={s.sourceKey} value={s.sourceKey}>{s.sourceName}（{s.hitCount}）</option>
              ))}
            </select>
          )}
          <button type="button" className="mini ghost" onClick={() => navigate('/cinema')}>返回影视</button>
        </div>
      </div>

      {streaming && !items.length && <CinemaPosterSkeleton count={14} />}
      {search.interrupted && (
        <CinemaError label={search.failed
          ? (query.length > 100 ? '关键词不能超过 100 个字符' : '搜索失败，请稍后再试')
          : '搜索连接中断，已保留收到的结果。'} retry={retry} />
      )}
      {search.done && !search.interrupted && !totalSources && <NoCinemaSources />}
      {search.done && <SourceIssues statuses={sourceStatuses} />}
      {search.done && !search.interrupted && totalSources > 0 && !items.length && (
        <p className="muted">没有找到匹配的作品，换个关键词试试。</p>
      )}
      {hits.length > 0 && (
        <div className="card-grid">
          {hits.map(item => <CinemaCard key={workKey(item)} item={item} showSource />)}
        </div>
      )}
    </section>
  )
}

function Discovery() {
  const caps = useCinemaRequest('capabilities', cinemaApi.capabilities)
  if (caps.failed) return <CinemaError label="暂时无法加载影视推荐" retry={caps.retry} />
  if (!caps.data) {
    return (
      <>
        <div className="skeleton-box hero-skeleton" role="status" aria-label="加载影视推荐" />
        <section style={{ marginTop: 30 }}>
          <div className="skeleton-box" style={{ width: 140, height: 22, marginBottom: 14, borderRadius: 8 }} />
          <CinemaPosterSkeleton count={7} />
        </section>
      </>
    )
  }
  return <Recommendations caps={caps.data} />
}

function useTrends(type: MediaType, tmdb: boolean, douban: boolean) {
  return useCinemaRequest<CinemaWork[]>(tmdb || douban ? `${tmdb ? 'tmdb' : 'douban'}:${type}` : null, async () => tmdb
    ? (await cinemaApi.tmdbDiscover({ type, feed: 'trending' })).items
    : (await cinemaApi.doubanDiscover({ type, tag: '热门', sort: 'recommend', page: 1 })).items)
}

function heroItems(type: MediaType, items: CinemaWork[] = []): HeroSlide[] {
  return items.map(item => ({ type, item }))
}

function Recommendations({ caps }: { caps: CinemaCapabilities }) {
  const { tmdbEnabled: tmdb, doubanEnabled: douban, enabledSourceCount } = caps
  const hasSources = enabledSourceCount > 0
  const [recType, setRecType] = useState<MediaType>('movie')
  const [rankTab, setRankTab] = useState<CinemaRankTab>('trending')

  const movies = useTrends('movie', tmdb, douban)
  const series = useTrends('tv', tmdb, douban)
  const featuredReq = recType === 'movie' ? movies : series

  const movieGenres = useCinemaRequest(tmdb ? 'movie' : null, () => cinemaApi.tmdbGenres('movie'))
  const tvGenres = useCinemaRequest(tmdb ? 'tv' : null, () => cinemaApi.tmdbGenres('tv'))
  const genres = [...(movieGenres.data?.genres ?? []), ...(tvGenres.data?.genres ?? [])]

  const recent = useCinemaRequest<CinemaWork[]>(tmdb || douban ? 'recent' : null, async () => tmdb
    ? (await cinemaApi.tmdbDiscover({ type: 'movie', feed: 'now_playing' })).items
    : (await cinemaApi.doubanDiscover({ type: 'movie', tag: '豆瓣高分', sort: 'rank', page: 1 })).items)

  const topRated = useCinemaRequest<CinemaWork[]>(tmdb ? 'tmdb:top_rated' : null, async () =>
    (await cinemaApi.tmdbDiscover({ type: 'movie', feed: 'top_rated' })).items)

  const doubanRank = useCinemaRequest<CinemaWork[]>(douban && tmdb ? 'douban:rank' : null, async () =>
    (await cinemaApi.doubanDiscover({ type: 'movie', tag: '豆瓣高分', sort: 'rank', page: 1 })).items)

  const doubanTags = useCinemaRequest(!tmdb && douban ? 'douban:tags' : null, () => cinemaApi.doubanTags('movie'))

  const sources = useCinemaSources(hasSources)
  const topSourceKeys = (() => {
    const list = sources.data ?? []
    if (!list.length) return []
    const nonFailed = list.filter(s => s.lastStatus !== 'FAILED')
    const pool = nonFailed.length ? nonFailed : list
    return [...pool]
      .sort((a, b) => {
        const aOk = a.lastStatus === 'OK' ? 0 : 1
        const bOk = b.lastStatus === 'OK' ? 0 : 1
        return aOk - bOk || (a.lastLatencyMs ?? 99999) - (b.lastLatencyMs ?? 99999)
      })
      .slice(0, LATEST_AGG_SOURCE_COUNT)
      .map(s => s.sourceKey)
  })()
  const latestKey = topSourceKeys.length ? `latest-agg:${topSourceKeys.join(',')}` : null

  // 多源自动聚合最近更新：并发拉取最快健康片源的最新电影/电视剧，按更新时间倒序并按片名去重（无需手动选源）
  const latest = useCinemaRequest(latestKey, async () => {
    const settled = await Promise.allSettled(
      topSourceKeys.map(key => cinemaApi.latest(key, { page: 1 })),
    )
    const succeeded: Array<{ sourceKey: string; pageCount: number; items: CinemaWork[] }> = []
    const rawPool: Array<import('../api').CinemaVodSummary> = []
    for (let i = 0; i < settled.length; i++) {
      const res = settled[i]
      if (res.status === 'fulfilled') {
        succeeded.push({ sourceKey: topSourceKeys[i], pageCount: res.value.pageCount, items: res.value.items })
        for (const item of res.value.items) {
          if (isMovieOrTvType(item.typeName)) rawPool.push(item)
        }
      }
    }
    if (!succeeded.length) {
      throw new Error('所有片源暂不可用')
    }

    const dedup = (items: Array<import('../api').CinemaVodSummary>) => {
      const sorted = [...items].sort((a, b) => {
        const coverDiff = Number(Boolean(b.cover)) - Number(Boolean(a.cover))
        if (coverDiff !== 0) return coverDiff
        return (b.updatedAt || '').localeCompare(a.updatedAt || '')
      })
      const out: Array<import('../api').CinemaVodSummary> = []
      const seen = new Set<string>()
      for (const item of sorted) {
        const key = normalizeVodTitle(item.title) || workKey(item)
        if (!seen.has(key)) {
          seen.add(key)
          out.push(item)
        }
      }
      return out
    }

    let merged = dedup(rawPool)
    // 若站点仅配置了 1–2 个片源导致首轮去重后不足 14 部，从首个可用片源续拉后续页补满
    if (merged.length < LATEST_TARGET_COUNT) {
      const primary = succeeded[0]
      for (let p = 2; p <= LATEST_FALLBACK_MAX_PAGES && p <= primary.pageCount && merged.length < LATEST_TARGET_COUNT; p++) {
        try {
          const extra = await cinemaApi.latest(primary.sourceKey, { page: p })
          for (const item of extra.items) {
            if (isMovieOrTvType(item.typeName)) rawPool.push(item)
          }
          merged = dedup(rawPool)
        } catch {
          break
        }
      }
    }
    return merged.slice(0, LATEST_TARGET_COUNT)
  })

  // Hero 候选：优先 TMDB 真实宽屏剧照，缺失时自动降级到海报（复用首页环境光+竖海报）
  // 电影与剧集的 TMDB 编号可相同，混合轮播始终保留各自的媒体类型。
  const trends = [...heroItems('movie', movies.data), ...heroItems('tv', series.data)]
  const stills = trends.filter(({ item }) => 'backdropProxyUrl' in item && item.backdropProxyUrl)
  const waitingHero = movies.loading || (!stills.length && series.loading)
  const fallbackHero = useTrends('movie', false, tmdb && douban && !waitingHero && !stills.length)
  const slides = stills.length ? stills
    : [...heroItems('movie', fallbackHero.data), ...trends, ...heroItems('movie', latest.data)].filter(({ item }) => poster(item))
  const heroSlides = Array.from(new Map(slides.map(slide => [slide.type + workKey(slide.item), slide])).values()).slice(0, 4)
  const loadingHero = waitingHero || fallbackHero.loading || (!heroSlides.length && (sources.loading || latest.loading))

  // 右侧榜单标签与条目（完全对齐首页 01-09 侧栏榜单）
  const rankTabs: SegmentedTabItem<CinemaRankTab>[] = tmdb
    ? [
        { value: 'trending', label: '热榜' },
        { value: 'top_rated', label: '高分' },
        ...(douban ? [{ value: 'douban' as const, label: '豆瓣' }] : []),
      ]
    : [
        { value: 'trending', label: '电影' },
        { value: 'top_rated', label: '剧集' },
      ]

  const rankItems: CinemaWork[] = tmdb
    ? (rankTab === 'top_rated'
        ? (topRated.data ?? [])
        : rankTab === 'douban'
          ? (doubanRank.data ?? [])
          : (movies.data ?? []))
    : (rankTab === 'top_rated' ? (series.data ?? []) : (movies.data ?? []))

  const featuredItems = (featuredReq.data ?? []).slice(0, 8)
  const recentItems = (recent.data ?? []).slice(0, 14)
  const latestItems = (latest.data ?? []).slice(0, 14)
  const exploreGenres = (movieGenres.data?.genres ?? []).slice(0, 16)
  const exploreDoubanTags = (doubanTags.data?.tags ?? FALLBACK_DOUBAN_TAGS).slice(0, 16)

  return (
    <>
      {loadingHero ? (
        <div className="skeleton-box hero-skeleton" role="status" aria-label="加载影视推荐" />
      ) : heroSlides.length > 0 ? (
        <CinemaHero items={heroSlides} genres={genres} />
      ) : null}

      {!hasSources && (
        <div style={{ marginTop: 18 }}>
          <NoCinemaSources />
        </div>
      )}

      {/* 70/30 非对称探索区：左侧 4×2 精选推荐网格 + 右侧多 Tab 影视榜单（与番剧/漫画首页完全统一） */}
      {(tmdb || douban) && (
        <section className="home-split-grid" style={{ marginTop: 30 }}>
          <div className="home-split-main">
            <div className="section-head">
              <h2>精选推荐</h2>
              <SegmentedTabs
                layoutId="cinema-rec-type"
                size="sm"
                tone="crimson"
                ariaLabel="精选类型"
                value={recType}
                onChange={setRecType}
                items={[
                  { value: 'movie', label: '电影' },
                  { value: 'tv', label: '剧集' },
                ]}
              />
            </div>

            {featuredReq.loading ? (
              <div className="card-grid card-grid-4">
                {Array.from({ length: 8 }).map((_, i) => (
                  <div key={i}>
                    <div className="skeleton-box card-skeleton-cover" />
                    <div className="skeleton-box card-skeleton-line" />
                    <div className="skeleton-box card-skeleton-line short" />
                  </div>
                ))}
              </div>
            ) : featuredReq.failed ? (
              <CinemaError label="精选推荐暂时不可用" retry={featuredReq.retry} />
            ) : featuredItems.length > 0 ? (
              <div className="card-grid card-grid-4">
                {featuredItems.map(item => (
                  <CinemaCard
                    key={workKey(item)}
                    item={item}
                    genres={genres}
                    mediaType={recType}
                  />
                ))}
              </div>
            ) : (
              <p className="muted">暂无推荐内容。</p>
            )}
          </div>

          <aside className="card home-rank-card">
            <div className="home-rank-head">
              <h2>影视榜单</h2>
              <SegmentedTabs
                layoutId="cinema-rank-tabs"
                size="sm"
                tone="crimson"
                ariaLabel="影视榜单切换"
                value={rankTab}
                onChange={setRankTab}
                items={rankTabs}
              />
            </div>

            {rankItems.length > 0 ? (
              <ol className="home-rank-list">
                {rankItems.slice(0, 9).map((it, i) => {
                  const sub = 'genreIds' in it
                    ? [it.year, it.genreIds.map(id => genres.find(g => g.id === id)?.name).filter(Boolean).slice(0, 2).join(' / ')].filter(Boolean).join(' · ')
                    : 'episodesInfo' in it
                      ? (it.episodesInfo || '豆瓣高分')
                      : [it.year, it.remarks].filter(Boolean).join(' · ')
                  const rate = 'rate' in it && it.rate ? it.rate : ''
                  return (
                    <li key={workKey(it)}>
                      <Link to={detailUrl(it, !tmdb && rankTab === 'top_rated' ? 'tv' : 'movie')} className="home-rank-row">
                        <span className={'rank-no tabular-nums' + (i < 3 ? ' top' : '')}>
                          {String(i + 1).padStart(2, '0')}
                        </span>
                        <span className="home-rank-thumb"><CoverImage src={poster(it)} alt="" /></span>
                        <span className="home-rank-info">
                          <span className="home-rank-title">{it.title}</span>
                          <span className="muted">{sub || '热映影视'}</span>
                        </span>
                        {rate && <span className="home-rank-metric tabular-nums">★ {rate}</span>}
                      </Link>
                    </li>
                  )
                })}
              </ol>
            ) : (
              <p className="muted" style={{ padding: '16px 4px', margin: 0 }}>正在加载榜单…</p>
            )}

            <Link to="/index?kind=cinema" className="home-rank-foot-link">
              查看完整影视索引 →
            </Link>
          </aside>
        </section>
      )}

      {/* 近期热映 / 口碑佳片（与首页「完结补番精选」统一横滑节奏） */}
      {(tmdb || douban) && (
        <section style={{ marginTop: 30 }}>
          <div className="section-head">
            <h2>{tmdb ? '近期热映' : '豆瓣口碑佳片'}</h2>
            <Link
              to={tmdb ? '/index?kind=cinema&channel=tmdb&feed=now_playing' : '/index?kind=cinema&channel=douban&sort=rank'}
              className="muted"
            >
              全部影视 →
            </Link>
          </div>
          {recent.loading ? (
            <CinemaPosterSkeleton count={7} />
          ) : recent.failed ? (
            <CinemaError label="近期热映暂时不可用" retry={recent.retry} />
          ) : recentItems.length > 0 ? (
            <CarouselRail ariaLabel={tmdb ? '近期热映' : '豆瓣口碑佳片'}>
              {recentItems.map(item => (
                <CinemaCard
                  key={workKey(item)}
                  item={item}
                  genres={genres}
                />
              ))}
            </CarouselRail>
          ) : (
            <p className="muted">暂无内容。</p>
          )}
        </section>
      )}

      {/* 最近更新（多源自动聚合去重最新电影/剧集，满宽 7 列网格，与番剧首页一致） */}
      {hasSources && (
        <section style={{ marginTop: 30 }}>
          <div className="section-head">
            <h2>最近更新</h2>
            <Link to="/index?kind=cinema&channel=latest" className="muted">全部片源 →</Link>
          </div>
          {sources.failed ? (
            <CinemaError label="暂时无法加载片源" retry={sources.retry} />
          ) : sources.loading || latest.loading ? (
            <CinemaPosterSkeleton count={14} />
          ) : latest.failed ? (
            <CinemaError label="最近更新暂时不可用" retry={latest.retry} />
          ) : latestItems.length > 0 ? (
            <div className="card-grid">
              {latestItems.map(item => (
                <CinemaCard key={workKey(item)} item={item} />
              ))}
            </div>
          ) : (
            <p className="muted">暂无更新内容。</p>
          )}
        </section>
      )}

      {/* 热门题材探索（与首页、漫画页底部探索卡完全一致） */}
      {(exploreGenres.length > 0 || (!tmdb && douban)) && (
        <section className="card home-explore-card" style={{ marginTop: 32 }}>
          <div className="section-head" style={{ marginBottom: 10 }}>
            <h2>热门题材探索</h2>
            <div className="row-inline">
              <Link to={tmdb ? '/index?kind=cinema&channel=tmdb&feed=top_rated' : '/index?kind=cinema&channel=douban&sort=rank'}
                    className="muted">
                高分影视 →
              </Link>
              <Link to="/index?kind=cinema" className="muted">影视索引 →</Link>
            </div>
          </div>
          <div className="explore-tags">
            {tmdb ? exploreGenres.map(g => (
              <Link
                key={g.id}
                to={`/index?kind=cinema&channel=tmdb&feed=discover&genre=${g.id}`}
                className="explore-tag-pill"
              >
                <span>{g.name}</span>
              </Link>
            )) : exploreDoubanTags.map(tag => (
              <Link
                key={tag}
                to={`/index?kind=cinema&channel=douban&tag=${encodeURIComponent(tag)}`}
                className="explore-tag-pill"
              >
                <span>{tag}</span>
              </Link>
            ))}
          </div>
        </section>
      )}
    </>
  )
}

/** 影视首屏 Hero：直接复用全站 .hero-slide + .hero-thumbs 视觉体系，宽屏剧照优先，竖海报自动降级。 */
function CinemaHero({ items, genres }: {
  items: HeroSlide[]
  genres: TmdbGenre[]
}) {
  const [idx, setIdx] = useState(0)
  const [hovered, setHovered] = useState(false)
  const [focused, setFocused] = useState(false)
  const [failed, setFailed] = useState<string[]>([])
  const [ready, setReady] = useState('')

  const current = idx % items.length
  const { item, type } = items[current]
  const href = detailUrl(item, type)
  const backdrop = 'backdropProxyUrl' in item ? item.backdropProxyUrl : ''
  const hasBanner = Boolean(backdrop && ready === backdrop && !failed.includes(backdrop))
  const rejectBackdrop = () => setFailed(prev => prev.includes(backdrop) ? prev : [...prev, backdrop])
  const coverSrc = poster(item)
  const originalTitle = 'originalTitle' in item && item.originalTitle !== item.title ? item.originalTitle : ''
  const genreLabels = 'genreIds' in item
    ? item.genreIds.map(id => genres.find(g => g.id === id)?.name).filter(Boolean).slice(0, 3)
    : []
  const rating = 'rate' in item && item.rate ? item.rate : ''
  const year = 'year' in item && item.year ? item.year : ''
  const overview = 'overview' in item ? item.overview : ''

  useEffect(() => {
    if (hovered || focused || items.length < 2 || matchMedia('(prefers-reduced-motion: reduce)').matches) return
    const timer = window.setInterval(() => setIdx(i => (i + 1) % items.length), 7000)
    return () => window.clearInterval(timer)
  }, [items.length, hovered, focused])

  return (
    <section
      className="hero-slide cinema-hero-slide"
      aria-label="精选推荐"
      onMouseEnter={() => setHovered(true)}
      onMouseLeave={() => setHovered(false)}
      onFocus={() => setFocused(true)}
      onBlur={e => setFocused(e.currentTarget.contains(e.relatedTarget))}
    >
      <div className={`hero-artwork ${hasBanner ? 'has-banner' : 'has-poster'}`}>
        {backdrop && !failed.includes(backdrop) && (
          <img
            key={backdrop}
            className="hero-landscape"
            src={backdrop}
            alt=""
            fetchPriority="high"
            onLoad={({ currentTarget }) => {
              if (currentTarget.naturalWidth > currentTarget.naturalHeight) setReady(backdrop)
              else rejectBackdrop()
            }}
            onError={rejectBackdrop}
          />
        )}
        <div className="hero-shade" />
        {!hasBanner && coverSrc && (
          <Link to={href} className="cinema-hero-poster" aria-label={`查看《${item.title}》详情`}>
            <CoverImage key={coverSrc} src={coverSrc} alt="" fallbackText={item.title} loading="eager" />
          </Link>
        )}
      </div>

      <div className="hero-content">
        <div className="hero-badges">
          <span className="hb hb-cinema">本周精选</span>
          {year && <span className="hb hb-on">{year}</span>}
          {genreLabels[0] && <span className="hb hb-on">{genreLabels[0]}</span>}
        </div>
        <h1><Link to={href}>{item.title}</Link></h1>
        {originalTitle && <p className="hero-sub">{originalTitle}</p>}
        <div className="hero-meta tabular-nums">
          {rating && <span className="star">★ {rating}</span>}
          {genreLabels.length > 0 && <span>{genreLabels.join(' · ')}</span>}
          {'typeName' in item && item.typeName && <span>{item.typeName}</span>}
          {'remarks' in item && item.remarks && <span>{item.remarks}</span>}
          {'episodesInfo' in item && item.episodesInfo && <span>{item.episodesInfo}</span>}
        </div>
        {overview && <p className="hero-desc">{overview}</p>}
        <div className="hero-actions">
          <Link className="pill hero-play" to={detailPlayUrl(item, type)}>
            <PlayIcon size={15} />
            立即播放
          </Link>
          <Link className="pill hero-sub-btn" to={href}>
            <InfoIcon size={15} />
            查看详情
          </Link>
        </div>
      </div>

      {items.length > 1 && (
        <div className="hero-thumbs">
          {items.map(({ item: slide, type: slideType }, i) => {
            const still = 'backdropProxyUrl' in slide && slide.backdropProxyUrl
            const thumbSrc = still && !failed.includes(still) ? still : poster(slide)
            return (
              <button
                type="button"
                key={slideType + workKey(slide)}
                className={'hero-thumb' + (i === current ? ' on' : '')}
                aria-pressed={i === current}
                onClick={() => setIdx(i)}
                title={slide.title}
              >
                <CoverImage src={thumbSrc} alt="" fallbackText={slide.title} loading="eager" />
                <span className="hero-thumb-title">{slide.title}</span>
              </button>
            )
          })}
        </div>
      )}
    </section>
  )
}
