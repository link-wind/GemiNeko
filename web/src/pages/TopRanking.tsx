import { useEffect, useState } from 'react'
import { Link, NavLink, useParams } from 'react-router-dom'
import { api, ApiError } from '../api'
import CoverImage from '../components/CoverImage'
import { SparklesIcon } from '../components/Icons'
import { pageTitle } from '../lib/brand'

interface RankingEntry {
  rank: number
  id: string
  title: string
  subtitle: string
  coverUrl: string
  href: string
  region: string
  rating: number | null
  ratingCount: number
  remarks: string
  tags: string[]
}

interface RankingPageData {
  slug: string
  kind: 'anime' | 'manga'
  region: string
  title: string
  subtitle: string
  description: string
  items: RankingEntry[]
}

const RANKING_TABS = [
  { slug: 'anime-jp', label: '高分日番' },
  { slug: 'anime-cn', label: '高分国创' },
  { slug: 'manga-jp', label: '高分日漫' },
  { slug: 'manga-cn', label: '高分国漫' },
  { slug: 'manga-kr', label: '高分韩漫' },
]

export default function TopRanking() {
  const { slug = 'anime-jp' } = useParams()
  const [data, setData] = useState<RankingPageData | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')

  useEffect(() => {
    let cancelled = false
    setLoading(true)
    setError('')
    void api.get<RankingPageData>(`/api/v1/seo/rankings/${encodeURIComponent(slug)}`)
      .then(res => {
        if (cancelled) return
        setData(res)
        document.title = pageTitle(res.title)
      })
      .catch(err => {
        if (cancelled) return
        setData(null)
        setError(err instanceof ApiError ? err.message : '加载榜单失败，请稍后重试')
      })
      .finally(() => {
        if (!cancelled) setLoading(false)
      })
    return () => { cancelled = true }
  }, [slug])

  return (
    <main className="page seo-hub-page">
      <section className="seo-hub-hero">
        <div className="seo-hub-eyebrow">
          <SparklesIcon size={14} />
          <span>{data?.subtitle ?? 'Bangumi & AniList 多源贝叶斯口碑排行榜'}</span>
        </div>
        <h1>{data?.title ?? '高分口碑排行榜'}</h1>
        <p className="muted">
          {data?.description ?? '基于 Bangumi 与 AniList 融合评分及评分人数贝叶斯加权排序，按地区呈现高口碑番剧与漫画佳作。'}
        </p>
        <nav className="seo-rank-tabs" aria-label="地区高分榜单切换">
          {RANKING_TABS.map(tab => (
            <NavLink
              key={tab.slug}
              to={`/top/${tab.slug}`}
              className={({ isActive }) => 'seo-rank-tab' + (isActive ? ' is-active' : '')}
            >
              {tab.label}
            </NavLink>
          ))}
          <Link to={data?.kind === 'manga' ? '/index?kind=manga' : '/index'} className="seo-rank-tab is-ghost">
            前往完整筛选索引 →
          </Link>
        </nav>
      </section>

      {loading && (
        <div className="page-center" style={{ minHeight: '34vh' }}>
          <span>正在加载高分榜单…</span>
        </div>
      )}

      {!loading && error && (
        <div className="card">
          <p className="error" style={{ margin: 0 }}>{error}</p>
          <p style={{ marginTop: 12 }}>
            <Link to="/top/anime-jp" className="pill">查看高分日本动画排行榜</Link>
          </p>
        </div>
      )}

      {!loading && data && data.items.length === 0 && (
        <p className="muted">该地区暂无有评分的作品。</p>
      )}

      {!loading && data && data.items.length > 0 && (
        <ol className="seo-rank-list">
          {data.items.map(item => {
            const medal = item.rank === 1 ? 'is-gold' : item.rank === 2 ? 'is-silver' : item.rank === 3 ? 'is-bronze' : ''
            return (
              <li key={item.id} className="seo-rank-item">
                <Link to={item.href} className="seo-rank-card">
                  <span className={`seo-rank-num tabular-nums ${medal}`.trim()}>
                    {item.rank}
                  </span>
                  <div className="seo-rank-cover">
                    <CoverImage src={item.coverUrl} alt={item.title} />
                  </div>
                  <div className="seo-rank-body">
                    <div className="seo-rank-head">
                      <h2>{item.title}</h2>
                      {item.rating !== null && item.rating > 0 && (
                        <span className="seo-rank-score tabular-nums">
                          ★ {item.rating.toFixed(1)}
                          {item.ratingCount > 0 ? <em> ({item.ratingCount}人)</em> : null}
                        </span>
                      )}
                    </div>
                    {item.subtitle && item.subtitle !== item.title && (
                      <div className="seo-rank-sub">{item.subtitle}</div>
                    )}
                    <div className="seo-rank-meta">
                      {item.remarks && <span>{item.remarks}</span>}
                      {item.tags.slice(0, 4).map(t => (
                        <span key={t} className="seo-rank-tag">{t}</span>
                      ))}
                    </div>
                  </div>
                </Link>
              </li>
            )
          })}
        </ol>
      )}
    </main>
  )
}
