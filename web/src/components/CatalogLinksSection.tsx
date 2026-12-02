import { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { api } from '../api'
import { sourceFullLabel } from '../lib/mediaFormat'

type RelatedAnime = { animeId: string; title: string }
type RelatedManga = { source: string; mangaId: string; title: string }
type RelatedItem = RelatedAnime | RelatedManga
type RelatedState =
  | { status: 'loading' | 'error' }
  | { status: 'ready'; items: RelatedItem[] }

export default function CatalogLinksSection({ endpoint, heading }: { endpoint: string; heading: string }) {
  const [retry, setRetry] = useState(0)
  const [state, setState] = useState<RelatedState>({ status: 'loading' })

  useEffect(() => {
    let active = true
    api.get<RelatedItem[]>(endpoint)
      .then(items => {
        if (active) setState(Array.isArray(items) ? { status: 'ready', items } : { status: 'error' })
      })
      .catch(() => {
        if (active) setState({ status: 'error' })
      })
    return () => { active = false }
  }, [endpoint, retry])

  if ((state.status === 'loading' && retry === 0)
      || (state.status === 'ready' && state.items.length === 0)) return null

  return (
    <section className="detail-catalog-links" aria-label={heading}>
      <div className="detail-sec-head">
        <h2 className="detail-sec-title">
          <span className="detail-sec-bar" aria-hidden="true" />
          {heading}
        </h2>
      </div>
      {state.status === 'ready' ? (
        <ul className="detail-catalog-link-list">
          {state.items.map(item => {
            const anime = 'animeId' in item
            const href = anime
              ? `/catalog/${item.animeId}`
              : `/manga-ext/${encodeURIComponent(item.mangaId)}?${new URLSearchParams({ source: item.source })}`
            return (
              <li key={href}>
                <Link to={href} className="detail-catalog-link">
                  <span>{item.title}</span>
                  {!anime && <span className="muted">{sourceFullLabel(item.source)}</span>}
                </Link>
              </li>
            )
          })}
        </ul>
      ) : (
        <div className="row-inline">
          <span role="status">{state.status === 'loading' ? '正在加载关联作品…' : '关联作品加载失败。'}</span>
          <button type="button" className="mini ghost" disabled={state.status === 'loading'}
                  onClick={() => {
                    setState({ status: 'loading' })
                    setRetry(value => value + 1)
                  }}>重试</button>
        </div>
      )}
    </section>
  )
}
