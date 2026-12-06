import {
  AlertCircle, ArrowLeft, Clapperboard, Compass, Film,
  Flame, Globe, RefreshCw, Search, Settings, X,
} from 'lucide-react'
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import {
  ApiError,
  cinemaApi,
  type CinemaCapabilities,
  type CinemaCategory,
  type CinemaChannel,
  type CinemaPageResult,
  type CinemaSearchResponse,
  type CinemaSourcePublic,
  type DoubanDiscoverPage,
  type TmdbDiscoverPage,
  type TmdbGenre,
} from '../api'
import { useAuth } from '../auth'
import CoverImage from '../components/CoverImage'
import Pagination from '../components/Pagination'
import EmptyState from '../components/ui/EmptyState'
import SegmentedTabs, { type SegmentedTabItem } from '../components/ui/SegmentedTabs'

const DOUBAN_FALLBACK_MOVIE_TAGS = ['热门', '最新', '豆瓣高分', '冷门佳片', '华语', '欧美', '韩国', '日本']
const DOUBAN_FALLBACK_TV_TAGS = ['热门', '国产剧', '综艺', '美剧', '日剧', '韩剧', '日本动画', '纪录片']

const TMDB_YEARS = (() => {
  const cur = new Date().getFullYear()
  const out: number[] = []
  for (let y = cur; y >= 1990; y--) out.push(y)
  return out
})()

function parsePositiveInt(raw: string | null, fallback = 1): number {
  const n = Number.parseInt(raw ?? '', 10)
  return Number.isFinite(n) && n > 0 ? n : fallback
}

function buildPlayUrl(sourceKey: string, vodId: string, title: string): string {
  const p = new URLSearchParams({ source: sourceKey, id: vodId, q: title })
  return `/cinema/play?${p.toString()}`
}

/** 影视专区首页：三通道发现（片源最新 / 豆瓣热榜 / 可选 TMDB）+ 多源并发聚合搜索。 */
export default function Cinema() {
  const { me } = useAuth()
  const isAdmin = me?.role?.toUpperCase() === 'ADMIN'
  const [params, setParams] = useSearchParams()

  // ── 能力与可用片源 ──
  const [caps, setCaps] = useState<CinemaCapabilities | null>(null)
  const [capsReady, setCapsReady] = useState(false)
  const [sources, setSources] = useState<CinemaSourcePublic[]>([])
  const [sourcesReady, setSourcesReady] = useState(false)
  const [capsError, setCapsError] = useState('')

  // URL 驱动参数
  const query = (params.get('q') ?? '').trim()
  const rawChannel = params.get('channel') as CinemaChannel | null
  const explicitChannel = rawChannel === 'latest' || rawChannel === 'douban' || rawChannel === 'tmdb'
  const channel: CinemaChannel = useMemo(() => {
    if (explicitChannel) {
      if (rawChannel === 'tmdb' && caps && !caps.tmdbEnabled) {
        return caps.enabledSourceCount > 0 ? 'latest' : 'douban'
      }
      return rawChannel
    }
    return caps?.defaultChannel ?? 'douban'
  }, [explicitChannel, rawChannel, caps])

  // 当 URL 未显式指定 channel 时等待 capabilities 返回后再决定首屏默认通道，避免首屏白发豆瓣请求
  const discoveryReady = explicitChannel || capsReady

  const selectedSource = params.get('source') || sources[0]?.sourceKey || ''
  const selectedTypeId = params.get('typeId') ? parsePositiveInt(params.get('typeId'), 0) : 0
  const page = parsePositiveInt(params.get('page'), 1)

  const mediaType: 'movie' | 'tv' = params.get('type') === 'tv' ? 'tv' : 'movie'
  const doubanTag = params.get('tag') || '热门'
  const doubanSort: 'recommend' | 'time' | 'rank' =
    params.get('sort') === 'time' ? 'time' : params.get('sort') === 'rank' ? 'rank' : 'recommend'

  const rawTmdbFeed = params.get('feed') || 'trending'
  const tmdbFeed = useMemo(() => {
    if (mediaType === 'tv' && rawTmdbFeed === 'now_playing') return 'on_the_air'
    if (mediaType === 'movie' && rawTmdbFeed === 'on_the_air') return 'now_playing'
    return rawTmdbFeed
  }, [mediaType, rawTmdbFeed])
  const tmdbGenre = params.get('genre') ? parsePositiveInt(params.get('genre'), 0) : 0
  const tmdbYear = params.get('year') ? parsePositiveInt(params.get('year'), 0) : 0
  const tmdbSort = params.get('sort') || 'popularity'

  const [searchInput, setSearchInput] = useState(query)
  useEffect(() => { setSearchInput(query) }, [query])

  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [reloadTick, setReloadTick] = useState(0)

  const [searchRes, setSearchRes] = useState<CinemaSearchResponse | null>(null)
  const [searchSourceFilter, setSearchSourceFilter] = useState<string>('')

  const [categories, setCategories] = useState<CinemaCategory[]>([])
  const [latestPage, setLatestPage] = useState<CinemaPageResult | null>(null)

  const [doubanTags, setDoubanTags] = useState<string[]>([])
  const [doubanPage, setDoubanPage] = useState<DoubanDiscoverPage | null>(null)

  const [tmdbGenres, setTmdbGenres] = useState<TmdbGenre[]>([])
  const [tmdbPage, setTmdbPage] = useState<TmdbDiscoverPage | null>(null)

  const reqSeqRef = useRef(0)

  const patchParams = useCallback((patch: Record<string, string | null>, replace = false) => {
    setParams(prev => {
      const next = new URLSearchParams(prev)
      for (const [k, v] of Object.entries(patch)) {
        if (v === null || v === '') next.delete(k)
        else next.set(k, v)
      }
      return next
    }, { replace })
  }, [setParams])

  // 初始化加载能力声明与启用片源（独立完成，避免一处失败互相阻塞）
  useEffect(() => {
    let active = true
    cinemaApi.capabilities()
      .then(c => {
        if (!active) return
        setCaps(c)
        setCapsError('')
      })
      .catch(e => {
        if (!active) return
        setCapsError(e instanceof ApiError ? e.message : '加载影视服务配置失败')
      })
      .finally(() => {
        if (active) setCapsReady(true)
      })

    cinemaApi.sources()
      .then(s => {
        if (!active) return
        setSources(s.items)
      })
      .catch(() => {
        // 片源摘要失败不影响直接搜索与发现
      })
      .finally(() => {
        if (active) setSourcesReady(true)
      })

    return () => { active = false }
  }, [])

  // ── 视图 A：多源并发搜索 ──
  useEffect(() => {
    if (!query) {
      reqSeqRef.current++
      setSearchRes(null)
      setSearchSourceFilter('')
      return
    }
    const seq = ++reqSeqRef.current
    setLoading(true)
    setError('')
    setSearchSourceFilter('')
    cinemaApi.search(query)
      .then(res => {
        if (seq !== reqSeqRef.current) return
        setSearchRes(res)
      })
      .catch(e => {
        if (seq !== reqSeqRef.current) return
        setSearchRes(null)
        setError(e instanceof ApiError ? e.message : '多源搜索失败，请稍后重试。')
      })
      .finally(() => {
        if (seq === reqSeqRef.current) setLoading(false)
      })
    return () => {
      reqSeqRef.current++
    }
  }, [query, reloadTick])

  // ── 视图 B1：片源分类 ──
  useEffect(() => {
    if (query || !discoveryReady || channel !== 'latest' || !selectedSource) {
      setCategories([])
      return
    }
    let active = true
    cinemaApi.categories(selectedSource)
      .then(res => { if (active) setCategories(res.items) })
      .catch(() => { if (active) setCategories([]) })
    return () => { active = false }
  }, [query, discoveryReady, channel, selectedSource])

  // ── 视图 B1：片源最新分页 ──
  useEffect(() => {
    if (query || !discoveryReady || channel !== 'latest') return
    if (!selectedSource) {
      reqSeqRef.current++
      setLatestPage(null)
      setLoading(!sourcesReady)
      setError('')
      return
    }
    const seq = ++reqSeqRef.current
    setLoading(true)
    setError('')
    cinemaApi.latest(selectedSource, { typeId: selectedTypeId || undefined, page })
      .then(res => {
        if (seq !== reqSeqRef.current) return
        setLatestPage(res)
      })
      .catch(e => {
        if (seq !== reqSeqRef.current) return
        setLatestPage(null)
        setError(e instanceof ApiError ? e.message : '读取片源最新列表失败。')
      })
      .finally(() => {
        if (seq === reqSeqRef.current) setLoading(false)
      })
    return () => {
      reqSeqRef.current++
    }
  }, [query, discoveryReady, sourcesReady, channel, selectedSource, selectedTypeId, page, reloadTick])

  // ── 视图 B2：豆瓣标签 ──
  useEffect(() => {
    if (query || !discoveryReady || channel !== 'douban') return
    let active = true
    cinemaApi.doubanTags(mediaType)
      .then(res => {
        if (active && res.tags.length > 0) setDoubanTags(res.tags)
      })
      .catch(() => {
        if (active) {
          setDoubanTags(mediaType === 'tv' ? DOUBAN_FALLBACK_TV_TAGS : DOUBAN_FALLBACK_MOVIE_TAGS)
        }
      })
    return () => { active = false }
  }, [query, discoveryReady, channel, mediaType])

  // ── 视图 B2：豆瓣发现分页 ──
  useEffect(() => {
    if (query || !discoveryReady || channel !== 'douban') return
    const seq = ++reqSeqRef.current
    setLoading(true)
    setError('')
    cinemaApi.doubanDiscover({ type: mediaType, tag: doubanTag, sort: doubanSort, page, limit: 21 })
      .then(res => {
        if (seq !== reqSeqRef.current) return
        setDoubanPage(res)
      })
      .catch(e => {
        if (seq !== reqSeqRef.current) return
        setDoubanPage(null)
        setError(e instanceof ApiError ? e.message : '豆瓣榜单加载失败，请稍后重试或切换其他通道。')
      })
      .finally(() => {
        if (seq === reqSeqRef.current) setLoading(false)
      })
    return () => {
      reqSeqRef.current++
    }
  }, [query, discoveryReady, channel, mediaType, doubanTag, doubanSort, page, reloadTick])

  // ── 视图 B3：TMDB 题材 ──
  useEffect(() => {
    if (query || !discoveryReady || channel !== 'tmdb' || !caps?.tmdbEnabled) return
    let active = true
    cinemaApi.tmdbGenres(mediaType)
      .then(res => { if (active) setTmdbGenres(res.genres) })
      .catch(() => { if (active) setTmdbGenres([]) })
    return () => { active = false }
  }, [query, discoveryReady, channel, mediaType, caps?.tmdbEnabled])

  // ── 视图 B3：TMDB 发现分页 ──
  useEffect(() => {
    if (query || !discoveryReady || channel !== 'tmdb' || !caps?.tmdbEnabled) return
    const seq = ++reqSeqRef.current
    setLoading(true)
    setError('')
    cinemaApi.tmdbDiscover({
      type: mediaType,
      feed: tmdbFeed,
      genre: tmdbGenre || undefined,
      year: tmdbYear || undefined,
      sort: tmdbSort,
      page,
    })
      .then(res => {
        if (seq !== reqSeqRef.current) return
        setTmdbPage(res)
      })
      .catch(e => {
        if (seq !== reqSeqRef.current) return
        setTmdbPage(null)
        setError(e instanceof ApiError ? e.message : 'TMDB 片库加载失败，请稍后重试。')
      })
      .finally(() => {
        if (seq === reqSeqRef.current) setLoading(false)
      })
    return () => {
      reqSeqRef.current++
    }
  }, [query, discoveryReady, channel, mediaType, tmdbFeed, tmdbGenre, tmdbYear, tmdbSort, page, caps?.tmdbEnabled, reloadTick])

  const channelTabs: SegmentedTabItem<CinemaChannel>[] = useMemo(() => {
    const tabs: SegmentedTabItem<CinemaChannel>[] = [
      { value: 'latest', label: '片源最新', icon: <Flame size={14} />, count: sources.length || undefined },
      { value: 'douban', label: '豆瓣热榜', icon: <Compass size={14} /> },
    ]
    if (caps?.tmdbEnabled) {
      tabs.push({ value: 'tmdb', label: 'TMDB 片库', icon: <Globe size={14} /> })
    }
    return tabs
  }, [caps?.tmdbEnabled, sources.length])

  function submitSearch(e: React.FormEvent) {
    e.preventDefault()
    const trimmed = searchInput.trim()
    if (!trimmed) {
      patchParams({ q: null })
      return
    }
    patchParams({ q: trimmed })
  }

  function switchChannel(next: CinemaChannel) {
    setParams(prev => {
      const p = new URLSearchParams()
      p.set('channel', next)
      if (next === 'latest' && prev.get('source')) {
        p.set('source', prev.get('source')!)
      }
      return p
    })
  }

  function triggerTitleSearch(title: string) {
    patchParams({ q: title })
  }

  const filteredSearchHits = useMemo(() => {
    if (!searchRes) return []
    if (!searchSourceFilter) return searchRes.items
    return searchRes.items.filter(it => it.sourceKey === searchSourceFilter)
  }, [searchRes, searchSourceFilter])

  const activeDoubanTags = doubanTags.length > 0
    ? doubanTags
    : (mediaType === 'tv' ? DOUBAN_FALLBACK_TV_TAGS : DOUBAN_FALLBACK_MOVIE_TAGS)

  const noConfiguredSourcesForSearch = sourcesReady
    && sources.length === 0
    && (!searchRes || searchRes.sourceStatuses.length === 0)

  return (
    <main className="cinema-page">
      <section className="cinema-hero">
        <div className="cinema-hero-head">
          <h1>影视空间</h1>
          <p className="muted">
            片源实时最新、豆瓣口碑热榜{caps?.tmdbEnabled ? '与 TMDB 全球片库' : ''} · 多片源并发聚合直连播放
          </p>
        </div>

        <form className="cinema-search-form" onSubmit={submitSearch} role="search">
          <div className="cinema-search-input-wrap">
            <Search size={16} aria-hidden="true" />
            <input
              type="text"
              value={searchInput}
              onChange={e => setSearchInput(e.target.value)}
              placeholder="搜索电影、剧集、综艺或演员…"
              aria-label="多源搜索影视"
            />
            {searchInput && (
              <button
                type="button"
                className="cinema-search-clear"
                aria-label="清空搜索"
                onClick={() => {
                  setSearchInput('')
                  if (query) patchParams({ q: null })
                }}
              >
                <X size={14} />
              </button>
            )}
          </div>
          <button type="submit" className="btn primary mini">搜索</button>
          {isAdmin && (
            <Link to="/settings?tab=admin#cinema-sources" className="btn ghost mini" title="管理影视片源">
              <Settings size={14} />
              <span>片源</span>
            </Link>
          )}
        </form>
      </section>

      {capsError && (
        <div className="cinema-alert" role="alert">
          <span><AlertCircle size={15} style={{ verticalAlign: -2, marginRight: 6 }} />{capsError}</span>
        </div>
      )}

      {/* ── 模式 1：多源并发搜索结果视图 ── */}
      {query ? (
        <section>
          <div className="cinema-toolbar">
            <div className="row-inline" style={{ gap: 10, flexWrap: 'wrap' }}>
              <button type="button" className="btn ghost mini" onClick={() => patchParams({ q: null })}>
                <ArrowLeft size={14} />
                <span>返回发现</span>
              </button>
              <strong>「{query}」多源搜索结果</strong>
              {searchRes && (
                <span className="muted tabular-nums">
                  共命中 {searchRes.totalHits} 条 · 参与 {searchRes.sourceStatuses.length} 个片源
                </span>
              )}
            </div>
            <button type="button" className="btn ghost mini" onClick={() => setReloadTick(t => t + 1)} disabled={loading}>
              <RefreshCw size={14} />
              <span>重新检索</span>
            </button>
          </div>

          {searchRes && searchRes.sourceStatuses.length > 0 && (
            <div className="cinema-filter-bar">
              <div className="cinema-filter-row">
                <span className="cinema-filter-label">片源状态</span>
                <button
                  type="button"
                  aria-pressed={searchSourceFilter === ''}
                  className={'cinema-chip' + (searchSourceFilter === '' ? ' is-active' : '')}
                  onClick={() => setSearchSourceFilter('')}
                >
                  全部 ({searchRes.totalHits})
                </button>
                {searchRes.sourceStatuses.map(st => {
                  const dotCls = st.status === 'OK' ? 'is-ok' : (st.status === 'TIMEOUT' || st.status === 'BUSY') ? 'is-warn' : 'is-fail'
                  const statusLabel = st.status === 'OK'
                    ? `${st.hitCount}条 · ${st.latencyMs}ms`
                    : st.status === 'TIMEOUT'
                      ? '超时'
                      : st.status === 'BUSY'
                        ? '繁忙'
                        : st.status === 'CIRCUIT_OPEN'
                          ? '熔断'
                          : '失败'
                  const label = `${st.sourceName} · ${statusLabel}`
                  return (
                    <button
                      key={st.sourceKey}
                      type="button"
                      aria-pressed={searchSourceFilter === st.sourceKey}
                      className={'cinema-chip' + (searchSourceFilter === st.sourceKey ? ' is-active' : '')}
                      title={st.error || label}
                      onClick={() => setSearchSourceFilter(cur => cur === st.sourceKey ? '' : st.sourceKey)}
                    >
                      <span className={`cinema-chip-dot ${dotCls}`} />
                      <span>{label}</span>
                    </button>
                  )
                })}
              </div>
            </div>
          )}

          {error && (
            <div className="cinema-alert" role="alert">
              <span>{error}</span>
              <button type="button" className="btn ghost mini" onClick={() => setReloadTick(t => t + 1)}>重试</button>
            </div>
          )}

          {loading ? (
            <CinemaSkeletonGrid count={14} />
          ) : error ? null : noConfiguredSourcesForSearch ? (
            <EmptyState
              icon={<Film size={28} />}
              title="尚未配置影视片源"
              description="当前站点还没有启用任何 MacCMS V10 片源。管理员可粘贴 MoonTV config.json 一键导入片源后即可解锁全网多源搜索与直连播放。"
              action={
                isAdmin ? (
                  <Link to="/settings?tab=admin#cinema-sources" className="btn primary">前往站点管理中心导入片源</Link>
                ) : (
                  <button type="button" className="btn ghost" onClick={() => patchParams({ q: null })}>返回浏览榜单</button>
                )
              }
            />
          ) : filteredSearchHits.length === 0 ? (
            <EmptyState
              icon={<Search size={28} />}
              title={`未找到「${query}」的可播资源`}
              description="可以尝试简化关键词（例如去掉季数或副标题），或请管理员在站点管理中心补充更多片源。"
              action={
                <button type="button" className="btn ghost" onClick={() => patchParams({ q: null })}>返回发现页</button>
              }
            />
          ) : (
            <div className="cinema-grid">
              {filteredSearchHits.map(item => (
                <Link
                  key={`${item.sourceKey}:${item.vodId}`}
                  to={buildPlayUrl(item.sourceKey, item.vodId, item.title)}
                  className="cinema-card"
                >
                  <div className="cinema-poster">
                    <CoverImage src={item.cover} alt={item.title} />
                    <span className="cinema-badge tl">{item.sourceName}</span>
                    {item.hasM3u8 && <span className="cinema-badge tr">M3U8</span>}
                    {item.remarks && <span className="cinema-badge br">{item.remarks}</span>}
                  </div>
                  <div className="cinema-card-title" title={item.title}>{item.title}</div>
                  <div className="cinema-card-meta">
                    {[item.year, item.area, item.typeName, item.episodeCount > 0 ? `${item.episodeCount}集` : '']
                      .filter(Boolean).join(' · ') || `${item.latencyMs}ms`}
                  </div>
                </Link>
              ))}
            </div>
          )}
        </section>
      ) : !discoveryReady ? (
        <CinemaSkeletonGrid count={14} />
      ) : (
        /* ── 模式 2：三通道发现视图 ── */
        <section>
          <div className="cinema-toolbar">
            <SegmentedTabs
              layoutId="cinema-channel-tabs"
              ariaLabel="影视发现通道"
              value={channel}
              onChange={switchChannel}
              items={channelTabs}
            />
            <button type="button" className="btn ghost mini" onClick={() => setReloadTick(t => t + 1)} disabled={loading}>
              <RefreshCw size={14} />
              <span>刷新</span>
            </button>
          </div>

          {/* 通道 1：片源实时最新（所见即播） */}
          {channel === 'latest' && (
            <>
              {sourcesReady && sources.length === 0 ? (
                <EmptyState
                  icon={<Clapperboard size={28} />}
                  title="尚未配置影视片源"
                  description="导入 MacCMS V10 / MoonTV 片源后即可按片源实时浏览最新更新电影与剧集，点击即播不落空。"
                  action={
                    <div className="row-inline" style={{ gap: 10, flexWrap: 'wrap', justifyContent: 'center' }}>
                      <button type="button" className="btn primary" onClick={() => switchChannel('douban')}>
                        先逛豆瓣热榜
                      </button>
                      {isAdmin && (
                        <Link to="/settings?tab=admin#cinema-sources" className="btn ghost">
                          前往导入 MoonTV 片源
                        </Link>
                      )}
                    </div>
                  }
                />
              ) : (
                <>
                  <div className="cinema-filter-bar">
                    <div className="cinema-filter-row">
                      <span className="cinema-filter-label">片源</span>
                      {sources.map(src => {
                        const dotCls = src.lastStatus === 'OK' ? 'is-ok' : src.lastStatus === 'FAILED' ? 'is-fail' : ''
                        return (
                          <button
                            key={src.sourceKey}
                            type="button"
                            aria-pressed={selectedSource === src.sourceKey}
                            className={'cinema-chip' + (selectedSource === src.sourceKey ? ' is-active' : '')}
                            onClick={() => patchParams({ channel: 'latest', source: src.sourceKey, typeId: null, page: null })}
                          >
                            <span className={`cinema-chip-dot ${dotCls}`} />
                            <span>{src.name}</span>
                            {src.lastLatencyMs !== null && <span className="muted">{src.lastLatencyMs}ms</span>}
                          </button>
                        )
                      })}
                    </div>
                    {categories.length > 0 && (
                      <div className="cinema-filter-row">
                        <span className="cinema-filter-label">分类</span>
                        <button
                          type="button"
                          aria-pressed={selectedTypeId === 0}
                          className={'cinema-chip' + (selectedTypeId === 0 ? ' is-active' : '')}
                          onClick={() => patchParams({ typeId: null, page: null })}
                        >
                          全部最新
                        </button>
                        {categories.map(cat => (
                          <button
                            key={cat.typeId}
                            type="button"
                            aria-pressed={selectedTypeId === cat.typeId}
                            className={'cinema-chip' + (selectedTypeId === cat.typeId ? ' is-active' : '')}
                            onClick={() => patchParams({ typeId: String(cat.typeId), page: null })}
                          >
                            {cat.name}
                          </button>
                        ))}
                      </div>
                    )}
                  </div>

                  {error && (
                    <div className="cinema-alert" role="alert">
                      <span>{error}</span>
                      <button type="button" className="btn ghost mini" onClick={() => setReloadTick(t => t + 1)}>重试</button>
                    </div>
                  )}

                  {loading ? (
                    <CinemaSkeletonGrid count={14} />
                  ) : latestPage && latestPage.items.length > 0 ? (
                    <>
                      <div className="cinema-grid">
                        {latestPage.items.map(item => (
                          <Link
                            key={`${item.sourceKey}:${item.vodId}`}
                            to={buildPlayUrl(item.sourceKey, item.vodId, item.title)}
                            className="cinema-card"
                          >
                            <div className="cinema-poster">
                              <CoverImage src={item.cover} alt={item.title} />
                              {item.typeName && <span className="cinema-badge tl">{item.typeName}</span>}
                              {item.hasM3u8 && <span className="cinema-badge tr">M3U8</span>}
                              {item.remarks && <span className="cinema-badge br">{item.remarks}</span>}
                            </div>
                            <div className="cinema-card-title" title={item.title}>{item.title}</div>
                            <div className="cinema-card-meta">
                              {[item.year, item.area, item.updatedAt ? item.updatedAt.slice(0, 10) : '']
                                .filter(Boolean).join(' · ') || item.sourceName}
                            </div>
                          </Link>
                        ))}
                      </div>
                      <Pagination
                        page={latestPage.page}
                        totalPages={latestPage.pageCount}
                        total={latestPage.total}
                        loading={loading}
                        onChange={next => patchParams({ page: next > 1 ? String(next) : null })}
                      />
                    </>
                  ) : !error ? (
                    <EmptyState icon={<Film size={28} />} title="该分类暂无条目" description="请切换其他分类或片源查看。" />
                  ) : null}
                </>
              )}
            </>
          )}

          {/* 通道 2：豆瓣权威热榜 */}
          {channel === 'douban' && (
            <>
              <div className="cinema-filter-bar">
                <div className="cinema-filter-row" style={{ justifyContent: 'space-between' }}>
                  <div className="cinema-filter-row">
                    <span className="cinema-filter-label">类型</span>
                    <button
                      type="button"
                      aria-pressed={mediaType === 'movie'}
                      className={'cinema-chip' + (mediaType === 'movie' ? ' is-active' : '')}
                      onClick={() => patchParams({ channel: 'douban', type: 'movie', tag: '热门', page: null })}
                    >
                      电影
                    </button>
                    <button
                      type="button"
                      aria-pressed={mediaType === 'tv'}
                      className={'cinema-chip' + (mediaType === 'tv' ? ' is-active' : '')}
                      onClick={() => patchParams({ channel: 'douban', type: 'tv', tag: '热门', page: null })}
                    >
                      剧集 / 综艺
                    </button>
                  </div>
                  <div className="cinema-filter-row">
                    <span className="cinema-filter-label">排序</span>
                    <select
                      className="cinema-select"
                      value={doubanSort}
                      aria-label="豆瓣排序"
                      onChange={e => patchParams({ sort: e.target.value, page: null })}
                    >
                      <option value="recommend">按热度</option>
                      <option value="time">按时间</option>
                      <option value="rank">按评分</option>
                    </select>
                  </div>
                </div>
                <div className="cinema-filter-row">
                  <span className="cinema-filter-label">标签</span>
                  {activeDoubanTags.map(t => (
                    <button
                      key={t}
                      type="button"
                      aria-pressed={doubanTag === t}
                      className={'cinema-chip' + (doubanTag === t ? ' is-active' : '')}
                      onClick={() => patchParams({ tag: t, page: null })}
                    >
                      {t}
                    </button>
                  ))}
                </div>
              </div>

              {error && (
                <div className="cinema-alert" role="alert">
                  <span>{error}</span>
                  <div className="row-inline" style={{ gap: 8 }}>
                    <button type="button" className="btn ghost mini" onClick={() => setReloadTick(t => t + 1)}>重试</button>
                    {sources.length > 0 && (
                      <button type="button" className="btn primary mini" onClick={() => switchChannel('latest')}>
                        改看片源最新
                      </button>
                    )}
                  </div>
                </div>
              )}

              {loading ? (
                <CinemaSkeletonGrid count={14} />
              ) : doubanPage && doubanPage.items.length > 0 ? (
                <>
                  <div className="cinema-grid">
                    {doubanPage.items.map(item => (
                      <button
                        key={item.doubanId}
                        type="button"
                        className="cinema-card"
                        onClick={() => triggerTitleSearch(item.title)}
                      >
                        <div className="cinema-poster">
                          <CoverImage src={item.coverProxyUrl} alt={item.title} />
                          {item.isNew && <span className="cinema-badge tl">新上线</span>}
                          {item.rate && <span className="cinema-badge tr is-rate">★ {item.rate}</span>}
                          {item.episodesInfo && <span className="cinema-badge br">{item.episodesInfo}</span>}
                        </div>
                        <div className="cinema-card-title" title={item.title}>{item.title}</div>
                        <div className="cinema-card-meta">点击多源搜片播放</div>
                      </button>
                    ))}
                  </div>
                  <div className="cinema-simple-pager">
                    <button
                      type="button"
                      className="pg-btn"
                      disabled={doubanPage.page <= 1}
                      onClick={() => patchParams({ page: doubanPage.page > 2 ? String(doubanPage.page - 1) : null })}
                    >
                      上一页
                    </button>
                    <span className="muted tabular-nums">第 {doubanPage.page} 页</span>
                    <button
                      type="button"
                      className="pg-btn"
                      disabled={!doubanPage.hasMore}
                      onClick={() => patchParams({ page: String(doubanPage.page + 1) })}
                    >
                      下一页
                    </button>
                  </div>
                </>
              ) : !error ? (
                <EmptyState icon={<Compass size={28} />} title="暂无豆瓣榜单条目" description="可切换其他标签或查看片源最新。" />
              ) : null}
            </>
          )}

          {/* 通道 3：可选 TMDB 全球片库 */}
          {channel === 'tmdb' && caps?.tmdbEnabled && (
            <>
              <div className="cinema-filter-bar">
                <div className="cinema-filter-row" style={{ justifyContent: 'space-between' }}>
                  <div className="cinema-filter-row">
                    <span className="cinema-filter-label">类型</span>
                    <button
                      type="button"
                      aria-pressed={mediaType === 'movie'}
                      className={'cinema-chip' + (mediaType === 'movie' ? ' is-active' : '')}
                      onClick={() => patchParams({
                        channel: 'tmdb',
                        type: 'movie',
                        feed: tmdbFeed === 'on_the_air' ? 'now_playing' : tmdbFeed,
                        genre: null,
                        page: null,
                      })}
                    >
                      电影
                    </button>
                    <button
                      type="button"
                      aria-pressed={mediaType === 'tv'}
                      className={'cinema-chip' + (mediaType === 'tv' ? ' is-active' : '')}
                      onClick={() => patchParams({
                        channel: 'tmdb',
                        type: 'tv',
                        feed: tmdbFeed === 'now_playing' ? 'on_the_air' : tmdbFeed,
                        genre: null,
                        page: null,
                      })}
                    >
                      剧集
                    </button>
                  </div>
                  <div className="cinema-filter-row">
                    <select
                      className="cinema-select"
                      value={tmdbYear || ''}
                      aria-label="按年份筛选"
                      onChange={e => patchParams({
                        feed: e.target.value ? 'discover' : tmdbFeed,
                        year: e.target.value || null,
                        page: null,
                      })}
                    >
                      <option value="">全部年份</option>
                      {TMDB_YEARS.map(y => <option key={y} value={y}>{y} 年</option>)}
                    </select>
                    <select
                      className="cinema-select"
                      value={tmdbSort}
                      aria-label="TMDB 排序"
                      onChange={e => patchParams({ feed: 'discover', sort: e.target.value, page: null })}
                    >
                      <option value="popularity">按热度</option>
                      <option value="rating">按高分</option>
                      <option value="date">按最新上映</option>
                    </select>
                  </div>
                </div>

                <div className="cinema-filter-row">
                  <span className="cinema-filter-label">榜单</span>
                  {[
                    { value: 'trending', label: '本周趋势' },
                    { value: mediaType === 'movie' ? 'now_playing' : 'on_the_air', label: mediaType === 'movie' ? '正在热映' : '正在热播' },
                    { value: 'top_rated', label: '高分经典' },
                    { value: 'discover', label: '多维片库' },
                  ].map(f => (
                    <button
                      key={f.value}
                      type="button"
                      aria-pressed={tmdbFeed === f.value}
                      className={'cinema-chip' + (tmdbFeed === f.value ? ' is-active' : '')}
                      onClick={() => patchParams({
                        feed: f.value,
                        genre: f.value === 'discover' ? (tmdbGenre ? String(tmdbGenre) : null) : null,
                        year: f.value === 'discover' ? (tmdbYear ? String(tmdbYear) : null) : null,
                        page: null,
                      })}
                    >
                      {f.label}
                    </button>
                  ))}
                </div>

                {tmdbGenres.length > 0 && (
                  <div className="cinema-filter-row">
                    <span className="cinema-filter-label">题材</span>
                    <button
                      type="button"
                      aria-pressed={tmdbGenre === 0}
                      className={'cinema-chip' + (tmdbGenre === 0 ? ' is-active' : '')}
                      onClick={() => patchParams({ genre: null, page: null })}
                    >
                      全部
                    </button>
                    {tmdbGenres.map(g => (
                      <button
                        key={g.id}
                        type="button"
                        aria-pressed={tmdbGenre === g.id}
                        className={'cinema-chip' + (tmdbGenre === g.id ? ' is-active' : '')}
                        onClick={() => patchParams({ feed: 'discover', genre: String(g.id), page: null })}
                      >
                        {g.name}
                      </button>
                    ))}
                  </div>
                )}
              </div>

              {error && (
                <div className="cinema-alert" role="alert">
                  <span>{error}</span>
                  <button type="button" className="btn ghost mini" onClick={() => setReloadTick(t => t + 1)}>重试</button>
                </div>
              )}

              {loading ? (
                <CinemaSkeletonGrid count={14} />
              ) : tmdbPage && tmdbPage.items.length > 0 ? (
                <>
                  <div className="cinema-grid">
                    {tmdbPage.items.map(item => (
                      <button
                        key={item.tmdbId}
                        type="button"
                        className="cinema-card"
                        title={item.overview || item.title}
                        onClick={() => triggerTitleSearch(item.title)}
                      >
                        <div className="cinema-poster">
                          <CoverImage src={item.coverProxyUrl} alt={item.title} />
                          {item.year && <span className="cinema-badge tl">{item.year}</span>}
                          {item.rate && <span className="cinema-badge tr is-rate">★ {item.rate}</span>}
                        </div>
                        <div className="cinema-card-title" title={item.title}>{item.title}</div>
                        <div className="cinema-card-meta">
                          {item.originalTitle && item.originalTitle !== item.title
                            ? item.originalTitle
                            : '点击多源搜片播放'}
                        </div>
                      </button>
                    ))}
                  </div>
                  <Pagination
                    page={tmdbPage.page}
                    totalPages={tmdbPage.totalPages}
                    total={tmdbPage.totalResults}
                    loading={loading}
                    onChange={next => patchParams({ page: next > 1 ? String(next) : null })}
                  />
                </>
              ) : !error ? (
                <EmptyState icon={<Globe size={28} />} title="暂无 TMDB 匹配条目" description="请放宽年份或题材筛选条件。" />
              ) : null}
            </>
          )}
        </section>
      )}
    </main>
  )
}

function CinemaSkeletonGrid({ count }: { count: number }) {
  return (
    <div className="cinema-grid" aria-busy="true" aria-label="正在加载影视内容">
      {Array.from({ length: count }, (_, i) => (
        <div key={i}>
          <div className="cinema-skeleton-poster" />
          <div className="cinema-skeleton-line" style={{ width: '82%' }} />
          <div className="cinema-skeleton-line" style={{ width: '54%', height: 11 }} />
        </div>
      ))}
    </div>
  )
}
