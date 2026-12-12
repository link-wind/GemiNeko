import { Clapperboard } from 'lucide-react'
import { useEffect, useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { cinemaApi, type CinemaChannel, type CinemaPageResult, type DoubanDiscoverPage, type TmdbDiscoverPage } from '../api'
import {
  CinemaCard,
  CinemaError,
  CinemaPosterSkeleton,
  CinemaSourcePicker,
  NoCinemaSources,
} from '../components/CinemaDiscovery'
import Pagination from '../components/Pagination'
import EmptyState from '../components/ui/EmptyState'
import { preferredSource, useCinemaRequest, useCinemaSources, workKey, type MediaType } from '../lib/cinema'

type Choice = [string, string]
type CinemaPage = TmdbDiscoverPage | DoubanDiscoverPage | CinemaPageResult

const currentYear = new Date().getFullYear()
const YEAR_PILLS: Choice[] = [
  ['', '全部年份'],
  ...Array.from({ length: 7 }, (_, i): Choice => {
    const y = String(currentYear - i)
    return [y, y]
  }),
]

function positive(raw: string | null) {
  const n = Number(raw)
  return Number.isInteger(n) && n > 0 ? n : 0
}

function Filters({
  label, value, choices, onChange, expandable = false, expanded = false, onToggleExpand,
}: {
  label: string
  value: string
  choices: Choice[]
  onChange: (value: string) => void
  expandable?: boolean
  expanded?: boolean
  onToggleExpand?: () => void
}) {
  const shown = expandable && !expanded ? choices.slice(0, 13) : choices
  return (
    <div className="filter-row">
      <span className="filter-label">{label}</span>
      <div className="filter-pills">
        {shown.map(([key, text]) => (
          <button
            key={key || '__all'}
            type="button"
            className={'idx-chip' + (value === key ? ' is-active is-cinema' : '')}
            onClick={() => onChange(key)}
          >
            {text}
          </button>
        ))}
        {expandable && choices.length > 13 && onToggleExpand && (
          <button type="button" className="idx-chip is-more" onClick={onToggleExpand}>
            {expanded ? '收起' : '更多 ▾'}
          </button>
        )}
      </div>
    </div>
  )
}

/** 统一索引页「影视」分支：与番剧/漫画索引共享完全一致的筛选面板、骨架屏、3:4 海报网格与双栏列表。 */
export default function CinemaIndexPanel({ viewMode }: { viewMode: 'grid' | 'list' }) {
  const navigate = useNavigate()
  const [params, setParams] = useSearchParams()
  const [qInput, setQInput] = useState('')
  const [expandFacets, setExpandFacets] = useState(false)

  const capabilities = useCinemaRequest('capabilities', cinemaApi.capabilities)
  const caps = capabilities.data
  const channels: [CinemaChannel, string][] = []
  if (caps?.tmdbEnabled) channels.push(['tmdb', 'TMDB 片库'])
  if (caps?.doubanEnabled) channels.push(['douban', '豆瓣片单'])
  if (caps && caps.enabledSourceCount > 0) channels.push(['latest', '片源片库'])

  const channel = (channels.find(([key]) => key === params.get('channel')) ?? channels[0])?.[0]
  const type: MediaType = params.get('type') === 'tv' ? 'tv' : 'movie'
  const page = Math.min(positive(params.get('page')) || 1, channel === 'douban' ? 10 : channel === 'latest' ? 200 : 500)
  const tag = params.get('tag') || '热门'
  const sort = params.get('sort')
  const doubanSort = sort === 'rank' || sort === 'time' ? sort : 'recommend'
  const tmdbSort = sort === 'rating' || sort === 'date' ? sort : 'popularity'
  const genre = positive(params.get('genre'))
  const rawYear = positive(params.get('year'))
  const year = rawYear >= 1900 && rawYear <= 2100 ? rawYear : 0
  const playing = type === 'movie' ? 'now_playing' : 'on_the_air'
  const rawFeed = params.get('feed')
  const feed = genre || year || rawFeed === 'discover' || tmdbSort !== 'popularity' ? 'discover'
    : rawFeed === 'now_playing' || rawFeed === 'on_the_air' ? playing
    : rawFeed === 'top_rated' ? 'top_rated' : 'trending'
  const typeId = positive(params.get('typeId'))

  const sources = useCinemaSources(channel === 'latest')
  const requestedSource = params.get('source')
  const source = sources.data?.find(s => s.sourceKey === requestedSource)?.sourceKey
    ?? (requestedSource ? '' : preferredSource(sources.data ?? [])?.sourceKey ?? '')

  const genres = useCinemaRequest(channel === 'tmdb' ? type : null, () => cinemaApi.tmdbGenres(type))
  const tags = useCinemaRequest(channel === 'douban' ? type : null, () => cinemaApi.doubanTags(type))
  const categories = useCinemaRequest(channel === 'latest' && source ? source : null, () => cinemaApi.categories(source))

  const queryKey = channel === 'tmdb' ? [channel, type, feed, genre, year, tmdbSort, page]
    : channel === 'douban' ? [channel, type, tag, doubanSort, page]
    : channel === 'latest' && source ? [channel, source, typeId, page] : null

  const results = useCinemaRequest<CinemaPage>(queryKey && JSON.stringify(queryKey), () => {
    if (channel === 'tmdb') return cinemaApi.tmdbDiscover({ type, feed, genre, year, sort: tmdbSort, page })
    if (channel === 'douban') return cinemaApi.doubanDiscover({ type, tag, sort: doubanSort, page, limit: 21 })
    return cinemaApi.latest(source, { typeId, page })
  })

  useEffect(() => {
    setExpandFacets(false)
  }, [channel, type, source])

  useEffect(() => {
    if (!channel) return
    const next = new URLSearchParams(params)
    next.set('kind', 'cinema')
    next.set('channel', channel)
    next.set('view', viewMode)
    if (channel === 'latest' && source) next.set('source', source)
    if (channel === 'tmdb' && feed !== 'trending') next.set('feed', feed)
    if (next.has('page')) next.set('page', String(page))
    if (next.toString() !== params.toString()) setParams(next, { replace: true })
  }, [channel, viewMode, source, feed, page, params, setParams])

  function update(patch: Record<string, string>) {
    const next = patch.channel ? new URLSearchParams({ kind: 'cinema' }) : new URLSearchParams(params)
    next.set('kind', 'cinema')
    next.set('view', viewMode)
    next.set('channel', channel)
    if (!patch.channel && channel === 'latest' && source) next.set('source', source)
    if (!patch.page) next.delete('page')
    for (const [key, value] of Object.entries(patch)) {
      if (value) next.set(key, value)
      else next.delete(key)
    }
    setParams(next)
  }

  function switchType(value: string) {
    const nextPlaying = value === 'tv' ? 'on_the_air' : 'now_playing'
    const nextFeed = feed === playing ? nextPlaying : feed
    update({ type: value, tag: '', genre: '', feed: channel === 'tmdb' ? nextFeed : '' })
  }

  function go(next: number) {
    update({ page: String(next) })
    window.scrollTo({ top: 0, behavior: 'smooth' })
  }

  function submitSearch() {
    const kw = qInput.trim()
    if (!kw) return
    navigate('/cinema?' + new URLSearchParams({ q: kw }))
  }

  function resetFilters() {
    const next = new URLSearchParams({ kind: 'cinema', view: viewMode })
    if (channel) next.set('channel', channel)
    setQInput('')
    setParams(next)
  }

  if (capabilities.failed) return <CinemaError label="无法加载影视索引" retry={capabilities.retry} />
  if (!caps) return <CinemaPosterSkeleton count={14} />
  if (!channel) return <NoCinemaSources />

  const data = results.data
  const facets = channel === 'tmdb' ? genres : channel === 'douban' ? tags : categories
  const genreChoices: Choice[] = genres.data?.genres.map(g => [String(g.id), g.name]) ?? []
  const categoryChoices: Choice[] = categories.data?.items.map(c => [String(c.typeId), c.name]) ?? []
  const rawTags = tags.data?.tags ?? []
  const tagChoices: Choice[] = (rawTags.includes(tag) ? rawTags : [tag, ...rawTags]).map(t => [t, t])

  const yearChoices: Choice[] = year && !YEAR_PILLS.some(([k]) => k === String(year))
    ? [YEAR_PILLS[0], [String(year), String(year)], ...YEAR_PILLS.slice(1)]
    : YEAR_PILLS

  const hasFilters = Boolean(
    (channel === 'tmdb' && (type !== 'movie' || feed !== 'trending' || genre || year || tmdbSort !== 'popularity'))
    || (channel === 'douban' && (type !== 'movie' || tag !== '热门' || doubanSort !== 'recommend'))
    || (channel === 'latest' && typeId > 0)
  )

  const totalCount = data
    ? ('totalResults' in data ? data.totalResults : 'total' in data ? data.total : data.items.length)
    : null

  const searchInline = (
    <div className="filter-search-inline">
      {totalCount !== null && (
        <span className="muted tabular-nums" style={{ fontSize: 12 }}>
          {'hasMore' in (data ?? {}) ? `本页 ${data!.items.length} 部` : `共 ${totalCount} 部`}
        </span>
      )}
      <input
        placeholder="搜索电影、剧集…"
        className="search"
        maxLength={100}
        value={qInput}
        onChange={e => setQInput(e.target.value)}
        onKeyDown={e => e.key === 'Enter' && submitSearch()}
      />
      <button type="button" className="mini pill space-btn-cinema" onClick={submitSearch} disabled={!qInput.trim()}>
        搜索
      </button>
      {hasFilters && (
        <button type="button" className="idx-chip is-reset" onClick={resetFilters}>
          重置条件
        </button>
      )}
    </div>
  )

  return (
    <>
      <div className="index-filter-panel card">
        <Filters label="来源" value={channel} choices={channels} onChange={value => update({ channel: value })} />

        {channel !== 'latest' && (
          <Filters label="类型" value={type} choices={[['movie', '电影'], ['tv', '剧集']]} onChange={switchType} />
        )}

        {channel === 'tmdb' && (
          <>
            <Filters
              label="榜单"
              value={feed}
              choices={[
                ['trending', '热门趋势'],
                [playing, type === 'movie' ? '近期热映' : '正在热播'],
                ['top_rated', '高分'],
                ['discover', '按条件发现'],
              ]}
              onChange={value => update({ feed: value, genre: '', year: '', sort: '' })}
            />
            {genreChoices.length > 0 && (
              <Filters
                label="题材"
                value={genre ? String(genre) : ''}
                choices={[['', '全部'], ...genreChoices]}
                onChange={value => update({ genre: value, feed: 'discover' })}
                expandable
                expanded={expandFacets}
                onToggleExpand={() => setExpandFacets(v => !v)}
              />
            )}
            <Filters
              label="年份"
              value={year ? String(year) : ''}
              choices={yearChoices}
              onChange={value => update({ year: value, feed: 'discover' })}
            />
            <div className="filter-row filter-row-actions">
              <span className="filter-label">排序</span>
              <div className="filter-pills">
                {([['popularity', '热度'], ['rating', '评分'], ['date', '最新']] as Choice[]).map(([key, text]) => (
                  <button
                    key={key}
                    type="button"
                    className={'idx-chip' + ((feed === 'discover' && tmdbSort === key) ? ' is-active is-cinema' : '')}
                    onClick={() => update({ sort: key, feed: 'discover' })}
                  >
                    {text}
                  </button>
                ))}
              </div>
              {searchInline}
            </div>
          </>
        )}

        {channel === 'douban' && (
          <>
            {tags.data && (
              <Filters
                label="标签"
                value={tag}
                choices={tagChoices}
                onChange={value => update({ tag: value })}
                expandable
                expanded={expandFacets}
                onToggleExpand={() => setExpandFacets(v => !v)}
              />
            )}
            <div className="filter-row filter-row-actions">
              <span className="filter-label">排序</span>
              <div className="filter-pills">
                {([['recommend', '推荐'], ['time', '最新'], ['rank', '高分']] as Choice[]).map(([key, text]) => (
                  <button
                    key={key}
                    type="button"
                    className={'idx-chip' + (doubanSort === key ? ' is-active is-cinema' : '')}
                    onClick={() => update({ sort: key })}
                  >
                    {text}
                  </button>
                ))}
              </div>
              {searchInline}
            </div>
          </>
        )}

        {channel === 'latest' && (
          <>
            {sources.failed && <CinemaError label="无法读取片源列表" retry={sources.retry} />}
            {sources.data && !source && <p role="alert">当前片源不可用，请切换片源。</p>}
            {categoryChoices.length > 0 && (
              <Filters
                label="分类"
                value={typeId ? String(typeId) : ''}
                choices={[['', '全部'], ...categoryChoices]}
                onChange={value => update({ typeId: value })}
                expandable
                expanded={expandFacets}
                onToggleExpand={() => setExpandFacets(v => !v)}
              />
            )}
            <div className="filter-row filter-row-actions">
              <span className="filter-label">片源</span>
              <div className="filter-pills">
                {sources.data?.length ? (
                  <CinemaSourcePicker sources={sources.data} value={source} onChange={value => update({ source: value, typeId: '' })} />
                ) : (
                  <span className="muted">加载片源中…</span>
                )}
              </div>
              {searchInline}
            </div>
          </>
        )}

        {facets.failed && <CinemaError label="筛选选项加载失败" retry={facets.retry} />}
      </div>

      {results.failed && <CinemaError label="影片加载失败，请重试或切换来源" retry={results.retry} />}

      {(results.loading || sources.loading) && !data ? (
        <CinemaPosterSkeleton count={14} />
      ) : data && data.items.length === 0 ? (
        <EmptyState
          icon={<Clapperboard size={22} />}
          title="当前筛选条件下暂无影视"
          description="尝试切换来源、放宽题材或年份条件，或直接搜索影片名称。"
          action={hasFilters ? (
            <button type="button" className="pill space-btn-cinema" onClick={resetFilters}>
              重置全部筛选
            </button>
          ) : undefined}
        />
      ) : data ? (
        <>
          <div
            className={viewMode === 'grid' ? 'card-grid' : 'index-list-grid'}
            style={{ opacity: results.loading ? 0.65 : 1, transition: 'opacity .15s' }}
          >
            {data.items.map(item => (
              <CinemaCard
                key={workKey(item)}
                item={item}
                genres={genres.data?.genres}
                mediaType={type}
                list={viewMode === 'list'}
              />
            ))}
          </div>

          {'hasMore' in data ? (
            <div className="cinema-simple-pager">
              <button type="button" className="mini ghost" disabled={page <= 1} onClick={() => go(page - 1)}>
                上一页
              </button>
              <span className="muted tabular-nums">第 {page} 页</span>
              <button type="button" className="mini ghost" disabled={!data.hasMore || page >= 10} onClick={() => go(page + 1)}>
                下一页
              </button>
            </div>
          ) : (
            <Pagination
              page={data.page}
              totalPages={'totalPages' in data ? data.totalPages : data.pageCount}
              total={'totalResults' in data ? data.totalResults : data.total}
              loading={results.loading}
              onChange={go}
            />
          )}
        </>
      ) : null}
    </>
  )
}
