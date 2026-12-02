import {
  Ban, BookOpen, Clock, Film, Flame, Play, Plus, Search as SearchIcon,
  Sparkles, Trash2, X,
} from 'lucide-react'
import { useEffect, useMemo, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { api, ApiError } from '../api'
import AnimePosterCard from '../components/AnimePosterCard'
import CoverImage from '../components/CoverImage'
import {
  clearRecentSearches, loadRecentSearches, pushRecentSearch,
} from '../components/ui/CommandPalette'
import EmptyState from '../components/ui/EmptyState'
import SegmentedTabs from '../components/ui/SegmentedTabs'
import { hdCover } from '../externalManga'
import { cleanMangaRemarks, cleanSubtitle, formatStatusLabel } from '../lib/mediaFormat'
import { useCatalogFavorites } from '../useCatalogFavorites'
import { mangaFavKey, useMangaFavorites } from '../useMangaFavorites'

interface CatalogHit {
  id: string; name: string; coverUrl: string; remarks: string; episodeCount: number
  workId: string | null; bangumiSubjectId: number | null; categoryName?: string | null
  rating?: number | null
}

interface StreamEntry {
  source: string; sourceName: string; id: string; readable: boolean
  coverUrl: string | null; remarks: string; workId: string | null
}
interface UnifiedMangaHit {
  title: string; altTitle: string; coverUrl: string | null
  primarySource: string; primarySourceName: string; primaryId: string
  workId: string | null; readable: boolean; remarks: string
  sourceCount: number; streams: StreamEntry[]
}

interface DocumentHit {
  docType: 'WORK' | 'ANIMATION' | 'ANIME_CATALOG' | 'MANGA_CATALOG'
  targetId: string
  title: string
  altTitles: string
  snippet: string
  sourceLabel: string
  score: number
  coverUrl: string | null
  remarks: string | null
  rating: number | null
  workId: string | null
  source: string | null
  sourceItemId: string | null
}

interface DocumentSearchResponse {
  q: string
  strategy: string
  semanticEnabled: boolean
  hits: DocumentHit[]
}

type SearchMode = 'fast' | 'smart' | 'lexical'
type FilterTab = 'all' | 'anime' | 'manga' | 'local'

const MAX_EXCLUDE_TERMS = 8
const MAX_EXCLUDE_LEN = 60
const QUICK_GENRES = ['热血', '奇幻', '冒险', '恋爱', '搞笑', '悬疑', '科幻', '治愈', '校园', '日常']
const PLOT_EXAMPLES = [
  '长生女法师在队友离世后重新踏上旅程',
  '社畜会计穿越到魔王城靠削减预算救老板',
  '迷宫探险缺粮只好把魔物做成料理',
  '在冬日雪山篝火旁露营的治愈日常',
]

function parseSearchMode(raw: string | null): SearchMode {
  if (raw === 'smart' || raw === 'lexical') return raw
  return 'fast'
}

function parseExcludeTerms(raw: string | null): string[] {
  if (!raw) return []
  const seen = new Set<string>()
  const list: string[] = []
  for (const part of raw.split(',')) {
    const term = part.trim().slice(0, MAX_EXCLUDE_LEN)
    if (!term || seen.has(term)) continue
    seen.add(term)
    list.push(term)
    if (list.length >= MAX_EXCLUDE_TERMS) break
  }
  return list
}

function mangaHref(source: string, id: string, title: string, workId?: string | null): string {
  if (source === 'local' || workId) return `/manga/${workId ?? id}`
  return `/manga-ext/${id}?${new URLSearchParams({ lang: 'all', source, title })}`
}

function docHitLinks(hit: DocumentHit): { detailHref: string; playHref: string | null; badge: string; tone: 'cyan' | 'rose' | 'neutral' } {
  switch (hit.docType) {
    case 'ANIME_CATALOG':
      return {
        detailHref: `/catalog/${hit.targetId}`,
        playHref: hit.workId ? `/works/${hit.workId}` : `/browse/${hit.targetId}`,
        badge: hit.sourceLabel || '番剧目录',
        tone: 'cyan',
      }
    case 'MANGA_CATALOG':
      return {
        detailHref: hit.source && hit.sourceItemId
          ? mangaHref(hit.source, hit.sourceItemId, hit.title, null)
          : `/search?q=${encodeURIComponent(hit.title)}`,
        playHref: null,
        badge: hit.sourceLabel || '漫画目录',
        tone: 'rose',
      }
    case 'WORK':
      return {
        detailHref: `/manga/${hit.targetId}`,
        playHref: null,
        badge: hit.sourceLabel || '站内作品',
        tone: 'rose',
      }
    case 'ANIMATION':
      return {
        detailHref: `/watch/${hit.targetId}`,
        playHref: `/watch/${hit.targetId}`,
        badge: hit.sourceLabel || '站内动画',
        tone: 'cyan',
      }
  }
}

interface SearchSnapshot {
  key: string
  structured: boolean
  catalog: CatalogHit[]
  manga: UnifiedMangaHit[]
  documents: DocumentHit[]
  usedStrategy: string | null
  semanticUnavailable: boolean
  errors: string[]
}

/** 现代全站搜索页：默认零模型目录快搜 + 智能剧情混合检索 + 字面排除词 + URL 同步与竞态防护。 */
export default function Search() {
  const [params, setParams] = useSearchParams()
  const q = params.get('q') ?? ''
  const query = q.trim()
  const mode = parseSearchMode(params.get('mode'))
  const excludeRaw = params.get('exclude')
  const excludeTerms = useMemo(() => parseExcludeTerms(excludeRaw), [excludeRaw])

  const useStructured = mode !== 'fast' || excludeTerms.length > 0
  const structuredStrategy = mode === 'smart' ? 'hybrid_rerank' : 'lexical'
  const requestKey = useMemo(
    () => JSON.stringify({ query, useStructured, structuredStrategy, excludeTerms }),
    [query, useStructured, structuredStrategy, excludeTerms],
  )

  const [tab, setTab] = useState<FilterTab>('all')
  const [excludeInput, setExcludeInput] = useState('')
  const [result, setResult] = useState<SearchSnapshot | null>(null)
  const [recent, setRecent] = useState<string[]>(loadRecentSearches)
  const [hotAnime, setHotAnime] = useState<string[]>([])
  const [hotManga, setHotManga] = useState<string[]>([])

  const animeFav = useCatalogFavorites()
  const mangaFav = useMangaFavorites()

  // 拉取热搜建议（仅首次加载用于丰富空态）
  useEffect(() => {
    void Promise.all([
      api.get<{ seasonalPicks?: { nameCn?: string; name: string }[] }>('/api/v1/recommendations/anime?limit=6')
        .then(r => (r.seasonalPicks ?? []).slice(0, 6).map(x => x.nameCn || x.name).filter(Boolean))
        .catch(() => [] as string[]),
      api.get<{ rows?: { items: { title: string }[] }[] }>('/api/v1/manga-discovery?limit=8')
        .then(r => (r.rows?.[0]?.items ?? []).slice(0, 6).map(x => x.title).filter(Boolean))
        .catch(() => [] as string[]),
    ]).then(([a, m]) => {
      setHotAnime(a)
      setHotManga(m)
    })
  }, [])

  function updateParams(mutate: (next: URLSearchParams) => void, replace = true) {
    const next = new URLSearchParams(params)
    mutate(next)
    setParams(next, { replace, preventScrollReset: true })
  }

  function setQ(value: string) {
    updateParams(next => {
      if (value) next.set('q', value)
      else next.delete('q')
    })
  }

  function setMode(nextMode: SearchMode) {
    setTab('all')
    updateParams(next => {
      if (nextMode === 'fast') next.delete('mode')
      else next.set('mode', nextMode)
    }, false)
  }

  function setExcludeList(terms: string[]) {
    const normalized = parseExcludeTerms(terms.join(','))
    updateParams(next => {
      if (normalized.length > 0) next.set('exclude', normalized.join(','))
      else next.delete('exclude')
    }, false)
  }

  function commitExcludeInput() {
    const parts = excludeInput.split(/[,，\s]+/).map(s => s.trim()).filter(Boolean)
    if (parts.length === 0) return
    setExcludeList([...excludeTerms, ...parts])
    setExcludeInput('')
  }

  function removeExcludeTerm(term: string) {
    setExcludeList(excludeTerms.filter(t => t !== term))
  }

  useEffect(() => {
    if (!query) {
      setResult(null)
      return
    }
    let active = true
    const timer = setTimeout(async () => {
      pushRecentSearch(query)
      setRecent(loadRecentSearches())

      if (useStructured) {
        try {
          const res = await api.post<DocumentSearchResponse>('/api/v1/search/documents', {
            q: query,
            strategy: structuredStrategy,
            limit: 24,
            ...(excludeTerms.length > 0 ? { excludeTerms } : {}),
          })
          if (!active) return
          setResult({
            key: requestKey,
            structured: true,
            catalog: [],
            manga: [],
            documents: res.hits ?? [],
            usedStrategy: res.strategy,
            semanticUnavailable: false,
            errors: [],
          })
        } catch (err) {
          if (!active) return
          const isSemantic503 = err instanceof ApiError
            && (err.status === 503 || err.code === 'SEMANTIC_UNAVAILABLE')
          setResult({
            key: requestKey,
            structured: true,
            catalog: [],
            manga: [],
            documents: [],
            usedStrategy: null,
            semanticUnavailable: isSemantic503,
            errors: [err instanceof Error ? err.message : '结构化检索失败'],
          })
        }
        return
      }

      const term = encodeURIComponent(query)
      const [anime, manga] = await Promise.allSettled([
        api.get<{ items: CatalogHit[] }>(`/api/v1/catalog-items?limit=14&page=1&q=${term}`),
        api.get<{ items: UnifiedMangaHit[] }>(`/api/v1/manga-discovery/search?q=${term}&source=all&limit=21`),
      ])
      if (!active) return
      const errors: string[] = []
      if (anime.status === 'rejected') errors.push(`番剧检索失败：${anime.reason instanceof Error ? anime.reason.message : '未知错误'}`)
      if (manga.status === 'rejected') errors.push(`漫画检索失败：${manga.reason instanceof Error ? manga.reason.message : '未知错误'}`)
      setResult({
        key: requestKey,
        structured: false,
        catalog: anime.status === 'fulfilled' ? anime.value.items ?? [] : [],
        manga: manga.status === 'fulfilled'
          ? (manga.value.items ?? []).filter(m => m.title && !/^(?:sitemap|robots|index)$/i.test(m.title.trim()))
          : [],
        documents: [],
        usedStrategy: null,
        semanticUnavailable: false,
        errors,
      })
    }, 320)
    return () => {
      active = false
      clearTimeout(timer)
    }
  }, [query, useStructured, structuredStrategy, excludeTerms, requestKey])

  function applyQuery(term: string, targetMode?: SearchMode) {
    setTab('all')
    updateParams(next => {
      next.set('q', term)
      if (targetMode) {
        if (targetMode === 'fast') next.delete('mode')
        else next.set('mode', targetMode)
      }
    }, false)
  }

  function handleClearHistory() {
    clearRecentSearches()
    setRecent([])
  }

  const current = result?.key === requestKey ? result : null
  const catalog = current?.catalog ?? []
  const mangaHits = current?.manga ?? []
  const documents = current?.documents ?? []
  const errors = current?.errors ?? []
  const searched = current !== null
  const loading = Boolean(query) && !searched

  const docAnimeCount = useMemo(() => documents.filter(d => d.docType === 'ANIME_CATALOG').length, [documents])
  const docMangaCount = useMemo(() => documents.filter(d => d.docType === 'MANGA_CATALOG').length, [documents])
  const docLocalCount = useMemo(
    () => documents.filter(d => d.docType === 'WORK' || d.docType === 'ANIMATION').length,
    [documents],
  )
  const visibleDocuments = useMemo(() => {
    if (tab === 'anime') return documents.filter(d => d.docType === 'ANIME_CATALOG')
    if (tab === 'manga') return documents.filter(d => d.docType === 'MANGA_CATALOG')
    if (tab === 'local') return documents.filter(d => d.docType === 'WORK' || d.docType === 'ANIMATION')
    return documents
  }, [documents, tab])

  const totalCount = useStructured ? documents.length : (catalog.length + mangaHits.length)
  const tabLabel = tab === 'anime' ? '番剧' : (tab === 'manga' ? '漫画' : '站内内容')
  const isTabEmpty = useStructured
    ? visibleDocuments.length === 0
    : (tab === 'anime' ? catalog.length === 0 : mangaHits.length === 0)
  const showAnime = !useStructured && (tab === 'all' || tab === 'anime') && catalog.length > 0
  const showManga = !useStructured && (tab === 'all' || tab === 'manga') && mangaHits.length > 0
  const modeTabValue: 'fast' | 'smart' = mode === 'smart' ? 'smart' : 'fast'

  return (
    <main className="watch-page">
      <section className="search-hero-card">
        <div className="search-hero-head">
          <div className="search-hero-top">
            <h1>全站搜索</h1>
            <p className="muted">
              {mode === 'smart'
                ? '多语言语义 + 字面混合重排，支持用剧情描述找作品，且自动拦截无关结果'
                : '默认零模型目录快搜，支持按需切换智能剧情检索与排除词 · 任意页面按 '}
              {mode !== 'smart' && <><kbd>⌘K</kbd> 随时快搜</>}
            </p>
          </div>
          <SegmentedTabs
            layoutId="search-mode-tabs"
            value={modeTabValue}
            onChange={next => setMode(next)}
            ariaLabel="检索模式"
            items={[
              { value: 'fast', label: '目录快搜' },
              { value: 'smart', label: '智能剧情' },
            ]}
          />
        </div>

        <div className="search-hero-bar">
          <SearchIcon size={18} className="search-hero-ico" />
          <input
            value={q}
            onChange={e => setQ(e.target.value)}
            placeholder={mode === 'smart'
              ? '描述剧情、角色或题材，例如「长生女法师重新旅行」…'
              : '输入番剧名、漫画名或关键词…'}
            aria-label="全站搜索"
            autoFocus
          />
          {q && (
            <button type="button" className="search-hero-clear" aria-label="清空" onClick={() => setQ('')}>
              <X size={15} />
            </button>
          )}
        </div>

        {/* 字面排除词筛选栏（最多 8 项，与后端 excludeTerms 契约对齐） */}
        <div className="search-exclude-row">
          <span className="search-exclude-label">
            <Ban size={13} />排除词
          </span>
          <div className="search-exclude-chips">
            {excludeTerms.map(term => (
              <span key={term} className="search-exclude-chip">
                <span>-{term}</span>
                <button
                  type="button"
                  aria-label={`移除排除词 ${term}`}
                  onClick={() => removeExcludeTerm(term)}
                >
                  <X size={12} />
                </button>
              </span>
            ))}
            {excludeTerms.length < MAX_EXCLUDE_TERMS && (
              <form
                className="search-exclude-form"
                onSubmit={e => {
                  e.preventDefault()
                  commitExcludeInput()
                }}
              >
                <input
                  value={excludeInput}
                  onChange={e => setExcludeInput(e.target.value)}
                  onKeyDown={e => {
                    if (e.key === ',' || e.key === '，') {
                      e.preventDefault()
                      commitExcludeInput()
                    }
                  }}
                  maxLength={MAX_EXCLUDE_LEN}
                  placeholder={excludeTerms.length === 0 ? '添加排除词（如 第二季、PV），回车生效' : '继续添加…'}
                  aria-label="添加字面排除词"
                />
                {excludeInput.trim() && (
                  <button type="submit" className="mini ghost" title="添加排除词">
                    <Plus size={12} />添加
                  </button>
                )}
              </form>
            )}
          </div>
          {excludeTerms.length > 0 && (
            <button type="button" className="mini ghost" onClick={() => setExcludeList([])}>
              清空排除
            </button>
          )}
        </div>

        {mode === 'lexical' && (
          <div className="search-mode-notice">
            <span>当前使用结构化字面检索（零模型，支持排除词）。</span>
            <button type="button" className="mini ghost" onClick={() => setMode('smart')}>尝试智能剧情</button>
            <button type="button" className="mini ghost" onClick={() => setMode('fast')}>切回目录快搜</button>
          </div>
        )}
      </section>

      {current?.semanticUnavailable && (
        <div className="search-fallback-banner" role="alert">
          <div>
            <strong>语义模型暂不可用</strong>
            <p className="muted">当前服务未启用本地 Embedding 模型；你可以改用结构化字面检索（保留排除词），或切回默认目录快搜。</p>
          </div>
          <div className="row-inline">
            <button type="button" className="pill mini" onClick={() => setMode('lexical')}>改用字面检索</button>
            <button type="button" className="ghost pill mini" onClick={() => setMode('fast')}>切回目录快搜</button>
          </div>
        </div>
      )}

      {!current?.semanticUnavailable && errors.map((err, i) => (
        <p key={i} className="error" style={{ marginTop: 10 }}>{err}</p>
      ))}

      {/* 丰富的空态发现面板 */}
      {!query && (
        <div className="search-discover-grid">
          {recent.length > 0 && (
            <section className="search-disc-card">
              <div className="row-between">
                <h2><Clock size={15} />最近搜索</h2>
                <button type="button" className="mini ghost" onClick={handleClearHistory}>
                  <Trash2 size={12} />清空
                </button>
              </div>
              <div className="search-chip-wrap">
                {recent.map(term => (
                  <button key={term} type="button" className="search-chip" onClick={() => applyQuery(term)}>
                    {term}
                  </button>
                ))}
              </div>
            </section>
          )}

          <section className="search-disc-card">
            <h2><Sparkles size={15} className="is-cyan" />试试按剧情智能搜索</h2>
            <div className="search-chip-wrap">
              {PLOT_EXAMPLES.map(example => (
                <button
                  key={example}
                  type="button"
                  className="search-chip is-cyan"
                  onClick={() => applyQuery(example, 'smart')}
                >
                  {example}
                </button>
              ))}
            </div>
          </section>

          {hotAnime.length > 0 && (
            <section className="search-disc-card">
              <h2><Flame size={15} className="is-cyan" />热门番剧推荐词</h2>
              <div className="search-chip-wrap">
                {hotAnime.map(term => (
                  <button key={term} type="button" className="search-chip is-cyan" onClick={() => applyQuery(term)}>
                    {term}
                  </button>
                ))}
              </div>
            </section>
          )}

          {hotManga.length > 0 && (
            <section className="search-disc-card">
              <h2><BookOpen size={15} className="is-rose" />热门漫画推荐词</h2>
              <div className="search-chip-wrap">
                {hotManga.map(term => (
                  <button key={term} type="button" className="search-chip is-rose" onClick={() => applyQuery(term)}>
                    {term}
                  </button>
                ))}
              </div>
            </section>
          )}

          <section className="search-disc-card is-wide">
            <h2><Sparkles size={15} />按题材直达索引</h2>
            <div className="search-chip-wrap">
              {QUICK_GENRES.map(g => (
                <Link key={`a-${g}`} to={`/index?genre=${encodeURIComponent(g)}`} className="search-chip is-cyan">
                  番剧 · {g}
                </Link>
              ))}
              {QUICK_GENRES.slice(0, 6).map(g => (
                <Link key={`m-${g}`} to={`/index?kind=manga&genre=${encodeURIComponent(g)}`} className="search-chip is-rose">
                  漫画 · {g}
                </Link>
              ))}
            </div>
          </section>
        </div>
      )}

      {/* 结果分类 Tab（带实时命中数） */}
      {query && (searched || loading) && !current?.semanticUnavailable && (
        <div className="search-result-bar">
          <SegmentedTabs
            layoutId="search-tabs"
            value={tab}
            onChange={setTab}
            ariaLabel="结果分类"
            items={useStructured
              ? [
                  { value: 'all', label: '全部', count: totalCount },
                  { value: 'anime', label: '番剧', count: docAnimeCount },
                  { value: 'manga', label: '漫画', count: docMangaCount },
                  ...(docLocalCount > 0 ? [{ value: 'local' as const, label: '站内内容', count: docLocalCount }] : []),
                ]
              : [
                  { value: 'all', label: '全部', count: totalCount },
                  { value: 'anime', label: '番剧', count: catalog.length },
                  { value: 'manga', label: '漫画', count: mangaHits.length },
                ]}
          />
          {useStructured && searched && (
            <span className="muted search-strategy-tag">
              {current?.usedStrategy === 'hybrid_rerank' ? '多语言混合重排' : '结构化字面检索'}
              {excludeTerms.length > 0 ? ` · 已排除 ${excludeTerms.length} 项` : ''}
            </span>
          )}
        </div>
      )}

      {/* 骨架屏加载态 */}
      {loading && (
        <div className="card-grid" style={{ marginTop: 20 }}>
          {Array.from({ length: 14 }).map((_, i) => (
            <div key={i}>
              <div className="skeleton-box card-skeleton-cover" />
              <div className="skeleton-box card-skeleton-line" />
              <div className="skeleton-box card-skeleton-line short" />
            </div>
          ))}
        </div>
      )}

      {/* 结构化智能剧情 / 排除词结果 */}
      {!loading && useStructured && visibleDocuments.length > 0 && (
        <section className="search-section">
          <div className="search-doc-grid">
            {visibleDocuments.map(hit => {
              const nav = docHitLinks(hit)
              const cover = hit.docType === 'MANGA_CATALOG' ? hdCover(hit.coverUrl) : hit.coverUrl
              const status = formatStatusLabel(hit.remarks)
              const isAnime = hit.docType === 'ANIME_CATALOG'
              const canFavManga = hit.docType === 'MANGA_CATALOG' && Boolean(hit.source && hit.sourceItemId)
              const mKey = canFavManga ? mangaFavKey(hit.source!, hit.sourceItemId!) : ''
              return (
                <article key={`${hit.docType}:${hit.targetId}`} className="search-doc-card">
                  <Link to={nav.detailHref} className="search-doc-cover" aria-label={hit.title}>
                    <CoverImage src={cover} alt={hit.title} />
                    {hit.rating != null && hit.rating > 0 && (
                      <span className="search-doc-rating tabular-nums">{hit.rating.toFixed(1)}</span>
                    )}
                  </Link>
                  <div className="search-doc-body">
                    <div className="search-doc-head">
                      <span className={`search-doc-badge is-${nav.tone}`}>
                        {hit.docType === 'ANIMATION' || isAnime ? <Film size={11} /> : <BookOpen size={11} />}
                        {nav.badge}
                      </span>
                      {status && <span className="search-doc-meta">{status}</span>}
                      {hit.remarks && hit.remarks !== status && (
                        <span className="search-doc-meta">{cleanMangaRemarks(hit.remarks) || hit.remarks}</span>
                      )}
                    </div>
                    <Link to={nav.detailHref} className="search-doc-title">{hit.title}</Link>
                    {hit.altTitles && (
                      <p className="search-doc-alt">{hit.altTitles}</p>
                    )}
                    {hit.snippet && (
                      <p className="search-doc-snippet">{hit.snippet}</p>
                    )}
                    <div className="search-doc-actions">
                      <Link to={nav.detailHref} className="btn mini ghost">查看详情</Link>
                      {nav.playHref && (
                        <Link to={nav.playHref} className="btn mini">
                          <Play size={12} />立即观看
                        </Link>
                      )}
                      {isAnime && (
                        <button
                          type="button"
                          className="mini ghost"
                          disabled={animeFav.busyId === hit.targetId}
                          onClick={() => void animeFav.toggle(hit.targetId, hit.title)}
                        >
                          {animeFav.favIds.has(hit.targetId) ? '已追番' : '追番'}
                        </button>
                      )}
                      {canFavManga && (
                        <button
                          type="button"
                          className="mini ghost"
                          disabled={mangaFav.busyKey === mKey}
                          onClick={() => void mangaFav.toggle(hit.source!, hit.sourceItemId!, hit.title)}
                        >
                          {mangaFav.isFavorited(hit.source!, hit.sourceItemId!) ? '已收藏' : '收藏'}
                        </button>
                      )}
                    </div>
                  </div>
                </article>
              )
            })}
          </div>
        </section>
      )}

      {/* 默认快速目录搜索结果：番剧 */}
      {!loading && showAnime && (
        <section className="search-section">
          <div className="section-head">
            <h2><span className="space-accent-bar is-cyan" style={{ display: 'inline-block', marginRight: 8, verticalAlign: -2 }} />番剧 <span className="space-sec-count tabular-nums">{catalog.length}</span></h2>
          </div>
          <div className="card-grid">
            {catalog.map(c => {
              const status = formatStatusLabel(c.remarks)
              const detailHref = `/catalog/${c.id}`
              const playHref = c.workId ? `/works/${c.workId}` : `/browse/${c.id}`
              return (
                <AnimePosterCard
                  key={c.id}
                  title={c.name}
                  coverUrl={c.bangumiSubjectId ? `/api/v1/bangumi-covers/${c.bangumiSubjectId}?size=large` : c.coverUrl}
                  detailHref={detailHref}
                  playHref={playHref}
                  topLeft={status}
                  rating={c.rating}
                  bottomRight={c.remarks && c.remarks !== status ? c.remarks : (c.episodeCount > 0 ? `${c.episodeCount} 集` : null)}
                  metaLeft={c.categoryName || '动画'}
                  favorited={animeFav.favIds.has(c.id)}
                  busy={animeFav.busyId === c.id}
                  onToggleFavorite={() => void animeFav.toggle(c.id, c.name)}
                />
              )
            })}
          </div>
        </section>
      )}

      {/* 默认快速目录搜索结果：漫画 */}
      {!loading && showManga && (
        <section className="search-section">
          <div className="section-head">
            <h2><span className="space-accent-bar is-rose" style={{ display: 'inline-block', marginRight: 8, verticalAlign: -2 }} />漫画 <span className="space-sec-count tabular-nums">{mangaHits.length}</span></h2>
          </div>
          <div className="card-grid">
            {mangaHits.map(m => {
              const href = mangaHref(m.primarySource, m.primaryId, m.title, m.workId)
              const isLocal = m.primarySource === 'local' || Boolean(m.workId)
              const remarks = cleanMangaRemarks(m.remarks)
              const status = formatStatusLabel(m.remarks)
              const key = mangaFavKey(m.primarySource, m.primaryId)
              const bestCover = m.coverUrl || m.streams?.find(s => Boolean(s.coverUrl))?.coverUrl || null
              return (
                <AnimePosterCard
                  key={`${m.primarySource}:${m.primaryId}`}
                  actionKind="read"
                  title={m.title}
                  coverUrl={hdCover(bestCover)}
                  detailHref={href}
                  playHref={href}
                  topLeft={status}
                  bottomRight={remarks || null}
                  metaLeft={cleanSubtitle(m.altTitle, m.primarySourceName || '跨源漫画')}
                  metaTag={m.sourceCount > 1 ? `${m.sourceCount} 源` : undefined}
                  canFavorite={!isLocal}
                  favorited={!isLocal && mangaFav.isFavorited(m.primarySource, m.primaryId)}
                  busy={mangaFav.busyKey === key}
                  onToggleFavorite={() => void mangaFav.toggle(m.primarySource, m.primaryId, m.title)}
                />
              )
            })}
          </div>
        </section>
      )}

      {searched && !loading && totalCount > 0 && tab !== 'all' && isTabEmpty
        && !errors.some(error => error.startsWith(tabLabel)) && (
          <div style={{ marginTop: 24 }}>
            <EmptyState
              icon={<SearchIcon size={22} />}
              title={`当前关键词没有${tabLabel}结果`}
              action={<button type="button" className="pill" onClick={() => setTab('all')}>查看全部结果</button>}
            />
          </div>
      )}

      {searched && !loading && totalCount === 0 && errors.length === 0 && !current?.semanticUnavailable && (
        <div style={{ marginTop: 24 }}>
          <EmptyState
            icon={<SearchIcon size={22} />}
            title={`未找到与「${query}」相关的作品`}
            description={useStructured
              ? '智能检索已自动过滤无关结果；你可以放宽排除词、精简描述，或切回目录快搜。'
              : '可以尝试更简短的关键词、切换到「智能剧情」按情节描述查找，或去全站索引浏览。'}
            action={
              <>
                {!useStructured && (
                  <button type="button" className="pill" onClick={() => setMode('smart')}>试试智能剧情搜索</button>
                )}
                {useStructured && (
                  <button type="button" className="pill" onClick={() => setMode('fast')}>切回目录快搜</button>
                )}
                {excludeTerms.length > 0 && (
                  <button type="button" className="ghost pill" onClick={() => setExcludeList([])}>清空排除词</button>
                )}
                <button type="button" className="ghost pill" onClick={() => setQ('')}>清空关键词</button>
                <Link to="/index" className="btn ghost pill">去全站索引</Link>
              </>
            }
          />
        </div>
      )}
    </main>
  )
}
