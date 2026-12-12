import {
  Activity, Download, Edit3, Eye, Film, Link2, Plus, RefreshCw, Trash2, Upload,
} from 'lucide-react'
import { useCallback, useEffect, useState } from 'react'
import {
  ApiError,
  cinemaApi,
  type AdminCinemaSource,
  type CinemaSubscriptionImportResult,
  type MoonTvImportResult,
} from '../api'
import { useToast } from './Toast'
import EmptyState from './ui/EmptyState'
import SegmentedTabs from './ui/SegmentedTabs'
import Switch from './ui/Switch'

const SAMPLE_MOONTV_PLACEHOLDER = `{
  "cache_time": 7200,
  "api_site": {
    "example_vod": {
      "name": "示例影视资源站",
      "api": "https://example.com/api.php/provide/vod",
      "detail": "https://example.com",
      "is_adult": false
    }
  }
}`

/** 站点管理中心 · 影视 MacCMS V10 / MoonTV 片源管理面板。 */
export default function CinemaSourceAdmin() {
  const { showToast } = useToast()
  const [sources, setSources] = useState<AdminCinemaSource[]>([])
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const [busyRowIds, setBusyRowIds] = useState<Record<string, boolean>>({})

  // MoonTV JSON / 远端订阅 / Base58 批量导入
  const [showImport, setShowImport] = useState(false)
  const [importKind, setImportKind] = useState<'json' | 'subscription'>('json')
  const [importMode, setImportMode] = useState<'merge' | 'replace'>('merge')
  const [importJson, setImportJson] = useState('')
  const [importResult, setImportResult] = useState<MoonTvImportResult | null>(null)
  const [subUrl, setSubUrl] = useState('')
  const [subRawText, setSubRawText] = useState('')
  const [subResult, setSubResult] = useState<CinemaSubscriptionImportResult | null>(null)

  // 单条新增/编辑表单
  const [showForm, setShowForm] = useState(false)
  const [editingId, setEditingId] = useState<string | null>(null)
  const [sourceKey, setSourceKey] = useState('')
  const [name, setName] = useState('')
  const [apiUrl, setApiUrl] = useState('')
  const [detailUrl, setDetailUrl] = useState('')
  const [priority, setPriority] = useState('100')
  const [isAdult, setIsAdult] = useState(false)
  const [enabled, setEnabled] = useState(true)

  const load = useCallback(async (silent = false) => {
    if (!silent) setLoading(true)
    try {
      const res = await cinemaApi.adminListSources()
      setSources(res.items)
      setError('')
    } catch (e) {
      setError(e instanceof ApiError ? e.message : '加载影视片源失败')
    } finally {
      if (!silent) setLoading(false)
    }
  }, [])

  useEffect(() => { void load() }, [load])

  function resetForm() {
    setEditingId(null)
    setSourceKey('')
    setName('')
    setApiUrl('')
    setDetailUrl('')
    setPriority('100')
    setIsAdult(false)
    setEnabled(true)
  }

  function startCreate() {
    resetForm()
    setShowImport(false)
    setShowForm(v => !v)
  }

  function startEdit(s: AdminCinemaSource) {
    setEditingId(s.id)
    setSourceKey(s.sourceKey)
    setName(s.name)
    setApiUrl(s.apiUrl)
    setDetailUrl(s.detailUrl)
    setPriority(String(s.priority))
    setIsAdult(s.isAdult)
    setEnabled(s.enabled)
    setShowImport(false)
    setShowForm(true)
  }

  async function saveSingle(e: React.FormEvent) {
    e.preventDefault()
    setBusy(true)
    setError('')
    const parsedPriority = Number.parseInt(priority, 10)
    const payload = {
      sourceKey: sourceKey.trim(),
      name: name.trim(),
      apiUrl: apiUrl.trim(),
      detailUrl: detailUrl.trim(),
      priority: Number.isFinite(parsedPriority) ? parsedPriority : 100,
      isAdult,
      enabled,
    }
    try {
      if (editingId) {
        await cinemaApi.adminUpdateSource(editingId, payload)
        showToast(`已更新片源「${payload.name}」`, 'success')
      } else {
        await cinemaApi.adminCreateSource(payload)
        showToast(`已添加片源「${payload.name}」`, 'success')
      }
      setShowForm(false)
      resetForm()
      await load(true)
    } catch (err) {
      const msg = err instanceof ApiError ? err.message : '保存片源失败'
      setError(msg)
      showToast(msg, 'error')
    } finally {
      setBusy(false)
    }
  }

  async function toggleEnabled(s: AdminCinemaSource) {
    if (busyRowIds[s.id]) return
    setBusyRowIds(prev => ({ ...prev, [s.id]: true }))
    try {
      const updated = await cinemaApi.adminUpdateSource(s.id, { enabled: !s.enabled })
      setSources(prev => prev.map(item => item.id === updated.id ? updated : item))
      showToast(`${s.name} 已${s.enabled ? '停用' : '启用'}`, 'info')
    } catch (err) {
      showToast(err instanceof ApiError ? err.message : '切换状态失败', 'error')
    } finally {
      setBusyRowIds(prev => { const next = { ...prev }; delete next[s.id]; return next })
    }
  }

  async function removeSource(s: AdminCinemaSource) {
    if (busyRowIds[s.id]) return
    if (!window.confirm(`确定删除影视片源「${s.name}（${s.sourceKey}）」吗？`)) return
    setBusyRowIds(prev => ({ ...prev, [s.id]: true }))
    try {
      await cinemaApi.adminDeleteSource(s.id)
      setSources(prev => prev.filter(item => item.id !== s.id))
      showToast(`已删除片源「${s.name}」`, 'info')
    } catch (err) {
      showToast(err instanceof ApiError ? err.message : '删除失败', 'error')
    } finally {
      setBusyRowIds(prev => { const next = { ...prev }; delete next[s.id]; return next })
    }
  }

  async function checkOne(s: AdminCinemaSource) {
    if (busyRowIds[s.id]) return
    setBusyRowIds(prev => ({ ...prev, [s.id]: true }))
    try {
      const updated = await cinemaApi.adminCheckSource(s.id)
      setSources(prev => prev.map(item => item.id === updated.id ? updated : item))
      if (updated.lastStatus === 'OK') {
        showToast(`${updated.name} 测活成功（${updated.lastLatencyMs ?? 0} ms）`, 'success')
      } else {
        showToast(`${updated.name} 测活失败：${updated.lastError || '未知错误'}`, 'error')
      }
    } catch (err) {
      showToast(err instanceof ApiError ? err.message : '测活请求失败', 'error')
    } finally {
      setBusyRowIds(prev => { const next = { ...prev }; delete next[s.id]; return next })
    }
  }

  async function checkAll() {
    setBusy(true)
    setError('')
    try {
      const res = await cinemaApi.adminCheckAllSources()
      setSources(res.items)
      const okCount = res.items.filter(s => s.enabled && s.lastStatus === 'OK').length
      const enabledCount = res.items.filter(s => s.enabled).length
      showToast(`批量测活完成：${okCount} / ${enabledCount} 个启用片源可用`, okCount > 0 ? 'success' : 'info')
    } catch (err) {
      const msg = err instanceof ApiError ? err.message : '批量测活失败'
      setError(msg)
      showToast(msg, 'error')
    } finally {
      setBusy(false)
    }
  }

  async function submitMoonTvImport() {
    let parsed: unknown
    try {
      parsed = JSON.parse(importJson)
    } catch {
      setError('粘贴的内容不是合法 JSON，请检查括号与逗号。')
      return
    }
    setBusy(true)
    setError('')
    setImportResult(null)
    try {
      const res = await cinemaApi.adminImportMoonTv(importMode, parsed)
      setImportResult(res)
      showToast(
        `导入完成：新增 ${res.imported}、更新 ${res.updated}、跳过 ${res.skipped}`
        + (res.deleted > 0 ? `、清理 ${res.deleted}` : '')
        + (res.rejected.length > 0 ? `、拦截 ${res.rejected.length}` : ''),
        res.rejected.length > 0 ? 'info' : 'success',
      )
      await load(true)
    } catch (err) {
      const msg = err instanceof ApiError ? err.message : 'MoonTV 配置导入失败'
      setError(msg)
      showToast(msg, 'error')
    } finally {
      setBusy(false)
    }
  }

  async function submitSubscriptionImport(dryRun: boolean) {
    const trimmedUrl = subUrl.trim()
    const trimmedRaw = subRawText.trim()
    if (!trimmedUrl && !trimmedRaw) {
      setError('请输入远端订阅 URL 或粘贴 Base58 / JSON 配置文本。')
      return
    }
    if (trimmedUrl && trimmedRaw) {
      setError('订阅 URL 与粘贴文本请二选一（清空其中一项再提交）。')
      return
    }
    setBusy(true)
    setError('')
    setSubResult(null)
    try {
      const res = await cinemaApi.adminImportSubscription({
        url: trimmedUrl || undefined,
        rawText: trimmedRaw || undefined,
        mode: importMode,
        dryRun,
      })
      setSubResult(res)
      if (dryRun) {
        showToast(
          `预检完成（${res.format.toUpperCase()}）：预计新增 ${res.imported}、更新 ${res.updated}、跳过 ${res.skipped}`
          + (res.rejected.length > 0 ? `、拦截 ${res.rejected.length}` : ''),
          'info',
        )
      } else {
        showToast(
          `订阅导入完成（${res.format.toUpperCase()}）：新增 ${res.imported}、更新 ${res.updated}、跳过 ${res.skipped}`
          + (res.deleted > 0 ? `、清理 ${res.deleted}` : '')
          + (res.rejected.length > 0 ? `、拦截 ${res.rejected.length}` : ''),
          res.rejected.length > 0 ? 'info' : 'success',
        )
        await load(true)
      }
    } catch (err) {
      const msg = err instanceof ApiError ? err.message : '远端订阅解析或导入失败'
      setError(msg)
      showToast(msg, 'error')
    } finally {
      setBusy(false)
    }
  }

  async function exportMoonTv() {
    setBusy(true)
    try {
      const data = await cinemaApi.adminExportMoonTv()
      const text = JSON.stringify(data, null, 2)
      let copied = false
      if (navigator.clipboard?.writeText) {
        try {
          await navigator.clipboard.writeText(text)
          copied = true
        } catch {
          copied = false
        }
      }
      if (copied) {
        showToast('已复制 MoonTV config.json 到剪贴板', 'success')
      } else {
        setImportKind('json')
        setImportJson(text)
        setShowImport(true)
        showToast('剪贴板不可用，已将导出的 MoonTV JSON 填入下方文本框', 'info')
      }
    } catch (err) {
      showToast(err instanceof ApiError ? err.message : '导出失败', 'error')
    } finally {
      setBusy(false)
    }
  }

  return (
    <section className="set-card" id="cinema-sources">
      <div className="set-card-head row-between" style={{ flexWrap: 'wrap', gap: 10 }}>
        <div>
          <h2>
            影视片源（MacCMS V10 / MoonTV）
            <span className="space-sec-count tabular-nums">{sources.length}</span>
          </h2>
          <p className="muted">
            管理电影/剧集多源聚合片源，支持 MoonTV <code>config.json</code>、TVBox（<code>sites</code>）、LibreTV（<code>apis</code>）与远端订阅 / Base58 预检导入、公网 SSRF 校验与实时测活。
          </p>
        </div>
        <div className="row-inline" style={{ gap: 8, flexWrap: 'wrap' }}>
          <button
            type="button"
            className="mini pill"
            onClick={() => { setShowForm(false); setShowImport(v => !v) }}
            disabled={busy}
          >
            <Upload size={13} />
            <span>{showImport ? '收起导入' : '导入片源 / 订阅'}</span>
          </button>
          <button type="button" className="mini ghost" onClick={startCreate} disabled={busy}>
            <Plus size={13} />
            <span>{showForm && !editingId ? '收起表单' : '新增片源'}</span>
          </button>
          <button type="button" className="mini ghost" onClick={() => void checkAll()} disabled={busy || sources.length === 0}>
            <Activity size={13} />
            <span>{busy ? '处理中…' : '全部测活'}</span>
          </button>
          <button type="button" className="mini ghost" onClick={() => void exportMoonTv()} disabled={busy || sources.length === 0}>
            <Download size={13} />
            <span>导出 JSON</span>
          </button>
        </div>
      </div>

      {error && <p className="error" role="alert">{error}</p>}

      {/* MoonTV JSON / 远端订阅 / Base58 批量导入框 */}
      {showImport && (
        <div className="set-import-box" style={{ marginBottom: 14 }}>
          <div className="row-between" style={{ flexWrap: 'wrap', gap: 8, marginBottom: 10 }}>
            <SegmentedTabs
              layoutId="cinema-import-kind"
              ariaLabel="导入方式"
              size="sm"
              tone="cyan"
              value={importKind}
              onChange={v => { setImportKind(v); setError('') }}
              items={[
                { value: 'json', label: '粘贴 MoonTV JSON' },
                { value: 'subscription', label: '远端订阅 / Base58' },
              ]}
            />
            <SegmentedTabs
              layoutId="cinema-import-mode"
              ariaLabel="MoonTV 导入模式"
              size="sm"
              tone="neutral"
              value={importMode}
              onChange={setImportMode}
              items={[
                { value: 'merge', label: '合并增量（merge）' },
                { value: 'replace', label: '全量覆盖（replace）' },
              ]}
            />
          </div>

          {importKind === 'json' ? (
            <>
              <textarea
                className="cinema-admin-textarea"
                value={importJson}
                onChange={e => setImportJson(e.target.value)}
                placeholder={SAMPLE_MOONTV_PLACEHOLDER}
                aria-label="MoonTV config.json 内容"
              />
              <div className="row-inline" style={{ gap: 8, marginTop: 10 }}>
                <button
                  type="button"
                  className="pill"
                  disabled={busy || !importJson.trim()}
                  onClick={() => void submitMoonTvImport()}
                >
                  {busy ? '导入中…' : '校验并导入'}
                </button>
                <button type="button" className="ghost pill" onClick={() => setShowImport(false)}>
                  取消
                </button>
              </div>
              {importResult && (
                <div className="set-status-note" style={{ marginTop: 10 }}>
                  <div>
                    导入汇总（{importResult.mode}）：新增 <strong>{importResult.imported}</strong>、
                    更新 <strong>{importResult.updated}</strong>、
                    未变更跳过 <strong>{importResult.skipped}</strong>
                    {importResult.deleted > 0 && <>、移除旧源 <strong>{importResult.deleted}</strong></>}
                    {importResult.rejected.length > 0 && <>、安全拦截 <strong>{importResult.rejected.length}</strong></>}
                  </div>
                  {importResult.rejected.length > 0 && (
                    <ul style={{ margin: '6px 0 0', paddingLeft: 18, fontSize: 12 }}>
                      {importResult.rejected.map((r, i) => (
                        <li key={`${r.key}-${i}`}><code>{r.key || '(空 key)'}</code>：{r.reason}</li>
                      ))}
                    </ul>
                  )}
                </div>
              )}
            </>
          ) : (
            <>
              <div style={{ display: 'grid', gap: 10 }}>
                <label style={{ display: 'grid', gap: 5, fontSize: 12.5 }}>
                  <span className="row-inline" style={{ gap: 6 }}>
                    <Link2 size={13} />
                    <span>远端订阅地址（公网 HTTPS/HTTP，自动识别 MoonTV / TVBox / LibreTV JSON 或 Base58）</span>
                  </span>
                  <input
                    type="url"
                    placeholder="https://example.com/tvbox.json 或 MoonTV / LibreTV 订阅链接"
                    value={subUrl}
                    onChange={e => setSubUrl(e.target.value)}
                  />
                </label>
                <label style={{ display: 'grid', gap: 5, fontSize: 12.5 }}>
                  <span>或直接粘贴 Base58 编码 / JSON 文本（与上方地址二选一）</span>
                  <textarea
                    className="cinema-admin-textarea"
                    style={{ minHeight: 110 }}
                    value={subRawText}
                    onChange={e => setSubRawText(e.target.value)}
                    placeholder="粘贴 Base58 编码字符串或标准 MoonTV JSON…"
                    aria-label="Base58 或 JSON 订阅文本"
                  />
                </label>
              </div>
              <div className="row-inline" style={{ gap: 8, marginTop: 10, flexWrap: 'wrap' }}>
                <button
                  type="button"
                  className="ghost pill"
                  disabled={busy || (!subUrl.trim() && !subRawText.trim())}
                  onClick={() => void submitSubscriptionImport(true)}
                >
                  <Eye size={13} />
                  <span>{busy ? '解析中…' : '预览解析（不入库）'}</span>
                </button>
                <button
                  type="button"
                  className="pill"
                  disabled={busy || (!subUrl.trim() && !subRawText.trim())}
                  onClick={() => void submitSubscriptionImport(false)}
                >
                  {busy ? '导入中…' : '确认导入'}
                </button>
                <button type="button" className="ghost pill" onClick={() => setShowImport(false)}>
                  取消
                </button>
              </div>
              {subResult && (
                <div className="set-status-note" style={{ marginTop: 10 }}>
                  <div>
                    {subResult.dryRun ? '预检预览' : '已执行导入'}（{subResult.format.toUpperCase()} / {subResult.mode}）：
                    新增 <strong>{subResult.imported}</strong>、
                    更新 <strong>{subResult.updated}</strong>、
                    未变更跳过 <strong>{subResult.skipped}</strong>
                    {subResult.deleted > 0 && <>、将移除旧源 <strong>{subResult.deleted}</strong></>}
                    {subResult.rejected.length > 0 && <>、安全拦截 <strong>{subResult.rejected.length}</strong></>}
                  </div>
                  {subResult.preview.length > 0 && (
                    <ul style={{ margin: '6px 0 0', paddingLeft: 18, fontSize: 12, maxHeight: 160, overflowY: 'auto' }}>
                      {subResult.preview.slice(0, 30).map(item => (
                        <li key={item.key}>
                          <code>[{item.action}]</code> <strong>{item.name}</strong>（<code>{item.key}</code>）
                          {item.isAdult && ' [18+]'}
                        </li>
                      ))}
                      {subResult.preview.length > 30 && (
                        <li className="muted">…其余 {subResult.preview.length - 30} 条已省略</li>
                      )}
                    </ul>
                  )}
                  {subResult.rejected.length > 0 && (
                    <ul style={{ margin: '6px 0 0', paddingLeft: 18, fontSize: 12 }}>
                      {subResult.rejected.map((r, i) => (
                        <li key={`${r.key}-${i}`}><code>{r.key || '(空 key)'}</code>：{r.reason}</li>
                      ))}
                    </ul>
                  )}
                </div>
              )}
            </>
          )}
        </div>
      )}

      {/* 单条新增 / 编辑表单 */}
      {showForm && (
        <form className="cinema-admin-form" onSubmit={e => void saveSingle(e)}>
          <label>
            片源 Key（小写字母/数字/_/-）
            <input
              required
              placeholder="例如：bfzy"
              value={sourceKey}
              onChange={e => setSourceKey(e.target.value)}
            />
          </label>
          <label>
            显示名称
            <input
              required
              placeholder="例如：暴风影视资源"
              value={name}
              onChange={e => setName(e.target.value)}
            />
          </label>
          <label style={{ gridColumn: '1 / -1' }}>
            MacCMS V10 API 地址（公网 http/https）
            <input
              required
              placeholder="https://example.com/api.php/provide/vod"
              value={apiUrl}
              onChange={e => setApiUrl(e.target.value)}
            />
          </label>
          <label>
            站点主页 URL（可选）
            <input
              placeholder="https://example.com"
              value={detailUrl}
              onChange={e => setDetailUrl(e.target.value)}
            />
          </label>
          <label>
            排序优先级（越小越靠前）
            <input
              type="number"
              min={0}
              max={10000}
              value={priority}
              onChange={e => setPriority(e.target.value)}
            />
          </label>
          <div className="row-inline" style={{ gap: 16 }}>
            <label style={{ flexDirection: 'row', alignItems: 'center', gap: 6 }}>
              <Switch checked={enabled} onChange={setEnabled} ariaLabel="启用该片源" />
              <span>启用</span>
            </label>
            <label style={{ flexDirection: 'row', alignItems: 'center', gap: 6 }}>
              <Switch checked={isAdult} onChange={setIsAdult} tone="rose" ariaLabel="标记为成人源" />
              <span>成人源（默认隐藏）</span>
            </label>
          </div>
          <div className="row-inline" style={{ gap: 8, justifyContent: 'flex-end' }}>
            <button type="submit" className="pill" disabled={busy}>
              {editingId ? '保存修改' : '确认添加'}
            </button>
            <button type="button" className="ghost pill" onClick={() => { setShowForm(false); resetForm() }}>
              取消
            </button>
          </div>
        </form>
      )}

      {/* 片源列表 */}
      {loading ? (
        <p className="muted" style={{ margin: '12px 0 0' }}>正在加载影视片源…</p>
      ) : sources.length === 0 ? (
        <EmptyState
          compact
          tone="neutral"
          icon={<Film size={20} />}
          title="还没有配置影视片源"
          description="点击「导入 MoonTV JSON」粘贴标准 api_site 清单，或手动新增单个 MacCMS V10 片源。"
        />
      ) : (
        <div className="cinema-admin-list">
          {sources.map(s => {
            const statusCls = s.lastStatus === 'OK' ? 'ok' : s.lastStatus === 'FAILED' ? 'fail' : 'unknown'
            const statusText = s.lastStatus === 'OK'
              ? `可用 · ${s.lastLatencyMs ?? 0}ms`
              : s.lastStatus === 'FAILED'
                ? '不可用'
                : '未测活'
            return (
              <div key={s.id} className="cinema-admin-row">
                <div className="cinema-admin-info">
                  <div className="cinema-admin-title">
                    <span>{s.name}</span>
                    <code className="muted" style={{ fontSize: 11.5 }}>{s.sourceKey}</code>
                    <span className={`cinema-status-pill ${statusCls}`} title={s.lastError || statusText}>
                      {statusText}
                    </span>
                    <span className="cinema-status-pill unknown">P{s.priority}</span>
                    {s.isAdult && <span className="cinema-status-pill fail">18+</span>}
                  </div>
                  <div className="cinema-admin-url">{s.apiUrl}</div>
                  {s.lastStatus === 'FAILED' && s.lastError && (
                    <div className="error" style={{ fontSize: 11.5, marginTop: 3 }}>
                      最近错误：{s.lastError}
                    </div>
                  )}
                </div>

                <div className="cinema-admin-actions">
                  <button
                    type="button"
                    className="mini ghost"
                    disabled={!!busyRowIds[s.id] || busy}
                    onClick={() => void checkOne(s)}
                  >
                    <RefreshCw size={13} className={busyRowIds[s.id] ? 'spin' : ''} />
                    <span>{busyRowIds[s.id] ? '处理中…' : '测活'}</span>
                  </button>
                  <button type="button" className="mini ghost" disabled={!!busyRowIds[s.id]} onClick={() => startEdit(s)}>
                    <Edit3 size={13} />
                    <span>编辑</span>
                  </button>
                  <Switch checked={s.enabled} onChange={() => void toggleEnabled(s)} ariaLabel={`切换 ${s.name}`} />
                  <button
                    type="button"
                    className="space-row-del"
                    title="删除片源"
                    aria-label={`删除片源 ${s.name}`}
                    disabled={!!busyRowIds[s.id]}
                    onClick={() => void removeSource(s)}
                  >
                    <Trash2 size={14} />
                  </button>
                </div>
              </div>
            )
          })}
        </div>
      )}
    </section>
  )
}
