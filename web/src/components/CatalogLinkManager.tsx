import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react'
import { api } from '../api'
import { sourceFullLabel } from '../lib/mediaFormat'

type MangaKey = { source: string; mangaId: string }
type ManagedLink = MangaKey & { title: string; evidenceNote: string }
type MangaCandidate = { source: string; sourceItemId: string; name: string }
type SourceOption = { id: string; name: string; capabilities: string[] }

export default function CatalogLinkManager({ animeId, onChange }: { animeId: string; onChange: () => void }) {
  const [open, setOpen] = useState(false)

  return (
    <details className="catalog-link-manager" onToggle={event => setOpen(event.currentTarget.open)}>
      <summary>管理原作关联</summary>
      {open && <CatalogLinkForm animeId={animeId} onChange={onChange} />}
    </details>
  )
}

function CatalogLinkForm({ animeId, onChange }: { animeId: string; onChange: () => void }) {
  const endpoint = `/api/v1/admin/catalog-items/${encodeURIComponent(animeId)}/manga-links`
  const [links, setLinks] = useState<ManagedLink[]>([])
  const [sources, setSources] = useState<SourceOption[]>([])
  const [source, setSource] = useState('')
  const [keyword, setKeyword] = useState('')
  const [candidates, setCandidates] = useState<MangaCandidate[] | null>(null)
  const [selected, setSelected] = useState('')
  const [evidence, setEvidence] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [message, setMessage] = useState('')
  const refreshSeq = useRef(0)
  const choice = candidates?.find(item => item.sourceItemId === selected)

  const refresh = useCallback(async () => {
    const seq = ++refreshSeq.current
    const items = await api.get<ManagedLink[]>(endpoint)
    if (seq === refreshSeq.current) setLinks(items)
  }, [endpoint])

  useEffect(() => {
    void refresh().catch(() => setError('无法读取已登记的关系。'))
    void api.get<SourceOption[]>('/api/v1/manga-sources').then(items => {
      const available = items.filter(item => item.capabilities.includes('DETAIL'))
      setSources(available)
      setSource(available[0]?.id ?? '')
    }).catch(() => setError('无法读取漫画来源。'))
  }, [refresh])

  async function search(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!source || !keyword.trim() || busy) return
    setBusy(true)
    setError('')
    setMessage('')
    setSelected('')
    setCandidates(null)
    const params = new URLSearchParams({ source, q: keyword.trim(), limit: '20' })
    try {
      const page = await api.get<{ items: MangaCandidate[] }>(`/api/v1/manga-catalog?${params}`)
      setCandidates(page.items)
    } catch (e) {
      setError(e instanceof Error ? e.message : '漫画目录查询失败。')
    } finally {
      setBusy(false)
    }
  }

  async function update(key: MangaKey, evidenceNote?: string) {
    if (busy) return
    setBusy(true)
    setError('')
    setMessage('')
    try {
      if (evidenceNote === undefined) {
        await api.delete(`${endpoint}?${new URLSearchParams(key)}`)
      } else {
        await api.put(endpoint, { ...key, evidenceNote })
        setEvidence('')
        setSelected('')
      }
      onChange()
      setMessage(evidenceNote === undefined ? '已撤销关联。' : '已登记关联。')
      await refresh()
    } catch (e) {
      setError(e instanceof Error ? e.message : '更新关联失败。')
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="catalog-link-manager-body">
      {links.length > 0 && (
        <ul className="catalog-link-manager-list">
          {links.map(link => (
            <li key={JSON.stringify([link.source, link.mangaId])} className="row-between">
              <div>
                <strong>{link.title}</strong> <span className="muted">{sourceFullLabel(link.source)} · {link.mangaId}</span>
                <p className="muted">{link.evidenceNote}</p>
              </div>
              <button type="button" className="mini ghost" disabled={busy}
                      aria-label={`撤销 ${link.title}（${link.mangaId}）关联`}
                      onClick={() => void update({ source: link.source, mangaId: link.mangaId })}>撤销</button>
            </li>
          ))}
        </ul>
      )}
      <form className="row-inline" onSubmit={event => void search(event)}>
        <label>漫画来源
          <select value={source} disabled={busy || sources.length === 0} onChange={event => {
            setSource(event.target.value)
            setSelected('')
            setCandidates(null)
          }}>
            {sources.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}
          </select>
        </label>
        <label>漫画名
          <input value={keyword} required disabled={busy} maxLength={100} onChange={event => {
            setKeyword(event.target.value)
            setSelected('')
            setCandidates(null)
          }} />
        </label>
        <button type="submit" className="mini" disabled={busy || !source || !keyword.trim()}>查找漫画</button>
      </form>
      {candidates && (candidates.length === 0 ? <p role="status">当前目录未找到漫画。</p> : (
        <form className="row-inline" onSubmit={event => {
          event.preventDefault()
          if (choice && evidence.trim()) {
            void update({ source: choice.source, mangaId: choice.sourceItemId }, evidence.trim())
          }
        }}>
          <label>目录条目
            <select value={selected} required disabled={busy} onChange={event => setSelected(event.target.value)}>
              <option value="">选择漫画</option>
              {candidates.map(item => <option key={item.sourceItemId} value={item.sourceItemId}>
                {item.name} · {item.sourceItemId}
              </option>)}
            </select>
          </label>
          <label>确认依据
            <input value={evidence} required disabled={busy} maxLength={500}
                   onChange={event => setEvidence(event.target.value)} />
          </label>
          <button type="submit" className="mini" disabled={busy || !choice || !evidence.trim()}>登记关联</button>
        </form>
      ))}
      {message && <p role="status">{message}</p>}
      {error && <p className="error" role="alert">{error}</p>}
    </div>
  )
}
