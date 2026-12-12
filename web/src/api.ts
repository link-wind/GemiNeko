// API 封装（DESIGN 16.2 错误结构 / SPA CSRF）。
// CSRF：从 XSRF-TOKEN Cookie 读取原始令牌，写 X-XSRF-TOKEN 头（Cookie 值已 URL 编码，需解码）。

export class ApiError extends Error {
  constructor(public code: string, message: string, public status: number,
              public details?: Record<string, unknown>) {
    super(message)
  }
}

function readCookie(name: string): string | null {
  const hit = document.cookie.split('; ').find(c => c.startsWith(name + '='))
  return hit ? decodeURIComponent(hit.slice(name.length + 1)) : null
}

async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  const xsrf = readCookie('XSRF-TOKEN')
  if (xsrf && method !== 'GET') headers['X-XSRF-TOKEN'] = xsrf

  const res = await fetch(path, {
    method,
    headers,
    credentials: 'same-origin',
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  if (res.status === 204) return undefined as T
  const data = await res.json().catch(() => ({}))
  if (!res.ok) {
    // 访客浏览（DESIGN 3.1/3.2）：不做任何自动跳转，保持访客停留当前页面；
    // 401 由页面/组件就地提示「需登录」（如收藏按钮触发 Toast）。避免进入页面即被弹去登录页。
    throw new ApiError(data.code ?? 'UNKNOWN', data.message ?? `请求失败（${res.status}）`, res.status, data.details)
  }
  return data as T
}

export const api = {
  get: <T>(path: string) => request<T>('GET', path),
  post: <T>(path: string, body?: unknown) => request<T>('POST', path, body ?? {}),
  patch: <T>(path: string, body?: unknown) => request<T>('PATCH', path, body),
  put: <T>(path: string, body?: unknown) => request<T>('PUT', path, body ?? {}),
  delete: <T>(path: string) => request<T>('DELETE', path),
}

/** 上传二进制到预签名地址（同源 /media 代理，避免跨域）。 */
export async function putPresigned(url: string, contentType: string, file: Blob): Promise<void> {
  const sameOrigin = url.replace(/^https?:\/\/[^/]+/, '/media')
  const res = await fetch(sameOrigin, {
    method: 'PUT',
    headers: { 'Content-Type': contentType },
    body: file,
  })
  if (!res.ok) throw new ApiError('UPLOAD_FAILED', `上传失败（${res.status}）`, res.status)
}

/** 签名读地址改走同源代理（D9）。 */
export function mediaUrl(url: string): string {
  return url.replace(/^https?:\/\/[^/]+/, '/media')
}

// ── 影视专区 Phase 1 类型与接口 ──

export type CinemaChannel = 'latest' | 'douban' | 'tmdb'

export interface CinemaCapabilities {
  doubanEnabled: boolean
  tmdbEnabled: boolean
  enabledSourceCount: number
  defaultChannel: CinemaChannel
}

export interface CinemaSourcePublic {
  sourceKey: string
  name: string
  priority: number
  lastStatus: 'UNKNOWN' | 'OK' | 'FAILED' | string
  lastLatencyMs: number | null
}

export interface CinemaCategory {
  typeId: number
  name: string
  parentId: number
}

export interface CinemaVodSummary {
  sourceKey: string
  sourceName: string
  vodId: string
  title: string
  cover: string
  remarks: string
  year: string
  area: string
  typeName: string
  updatedAt: string
  episodeCount: number
  hasM3u8: boolean
}

export interface CinemaPageResult {
  sourceKey: string
  sourceName: string
  page: number
  pageCount: number
  total: number
  items: CinemaVodSummary[]
}

export interface CinemaSourceStatus {
  sourceKey: string
  sourceName: string
  status: 'OK' | 'TIMEOUT' | 'CIRCUIT_OPEN' | 'FAILED' | string
  latencyMs: number
  hitCount: number
  error: string
}

export interface CinemaSearchHit extends CinemaVodSummary {
  latencyMs: number
  matchScore: number
}

export interface CinemaSearchResponse {
  query: string
  totalHits: number
  items: CinemaSearchHit[]
  sourceStatuses: CinemaSourceStatus[]
}

export interface CinemaPlayEpisode {
  ordinal: number
  title: string
  url: string
  kind: 'hls' | 'mp4' | 'embed'
}

export interface CinemaPlayLine {
  name: string
  m3u8: boolean
  episodes: CinemaPlayEpisode[]
}

export interface CinemaVodDetail {
  sourceKey: string
  sourceName: string
  vodId: string
  title: string
  subTitle: string
  cover: string
  remarks: string
  year: string
  area: string
  typeName: string
  director: string
  actors: string
  summary: string
  updatedAt: string
  playLines: CinemaPlayLine[]
}

export interface DoubanItem {
  doubanId: string
  title: string
  rate: string
  coverProxyUrl: string
  doubanUrl: string
  episodesInfo: string
  isNew: boolean
}

export interface DoubanDiscoverPage {
  type: 'movie' | 'tv'
  tag: string
  sort: 'recommend' | 'time' | 'rank'
  page: number
  limit: number
  hasMore: boolean
  items: DoubanItem[]
}

export interface TmdbGenre {
  id: number
  name: string
}

export interface TmdbItem {
  tmdbId: number
  title: string
  originalTitle: string
  overview: string
  releaseDate: string
  year: string
  rate: string
  coverProxyUrl: string
  backdropProxyUrl: string
  genreIds: number[]
}

export interface TmdbDetail extends Omit<TmdbItem, 'genreIds'> {
  type: 'movie' | 'tv'
  tagline: string
  voteCount: number
  runtimeMinutes: number
  seasonCount: number
  episodeCount: number
  status: string
  countries: string[]
  genres: TmdbGenre[]
  directors: string[]
  cast: string[]
  recommendations: TmdbItem[]
}

export interface TmdbDiscoverPage {
  type: 'movie' | 'tv'
  feed: string
  genreId: number | null
  year: number | null
  sort: string
  page: number
  totalPages: number
  totalResults: number
  items: TmdbItem[]
}

export interface AdminCinemaSource {
  id: string
  sourceKey: string
  name: string
  apiUrl: string
  detailUrl: string
  isAdult: boolean
  enabled: boolean
  priority: number
  lastCheckedAt: string | null
  lastStatus: 'UNKNOWN' | 'OK' | 'FAILED' | string
  lastLatencyMs: number | null
  lastError: string
  createdAt: string
  updatedAt: string
}

export interface AdminCinemaSourceInput {
  sourceKey?: string
  name?: string
  apiUrl?: string
  detailUrl?: string
  isAdult?: boolean
  enabled?: boolean
  priority?: number
}

export interface MoonTvImportResult {
  mode: string
  imported: number
  updated: number
  skipped: number
  deleted: number
  rejected: Array<{ key: string; reason: string }>
}

export interface MoonTvExport {
  cache_time: number
  api_site: Record<string, { api: string; name: string; detail: string; is_adult: boolean }>
}

export interface CinemaSubscriptionPreviewSite {
  key: string
  name: string
  api: string
  detail: string
  isAdult: boolean
  action: 'ADD' | 'UPDATE' | 'SKIP' | string
}

export interface CinemaSubscriptionImportResult {
  mode: string
  dryRun: boolean
  format: 'json' | 'base58' | string
  imported: number
  updated: number
  skipped: number
  deleted: number
  preview: CinemaSubscriptionPreviewSite[]
  rejected: Array<{ key: string; reason: string }>
}

export interface CinemaProgressSnapshot {
  sourceKey: string
  vodId: string
  title: string
  coverUrl: string | null
  lineIndex: number
  lineName: string | null
  ordinal: number
  episodeLabel: string | null
  positionMs: number
  durationMs: number | null
  version: number
  updatedAt: string | null
}

export interface CinemaProgressSaveInput {
  sourceKey: string
  vodId: string
  title: string
  coverUrl?: string | null
  lineIndex: number
  lineName?: string | null
  ordinal: number
  episodeLabel?: string | null
  positionMs: number
  durationMs?: number | null
  expectedVersion: number
}

export const cinemaApi = {
  capabilities: () => api.get<CinemaCapabilities>('/api/v1/cinema/capabilities'),
  sources: () => api.get<{ items: CinemaSourcePublic[] }>('/api/v1/cinema/sources'),
  categories: (sourceKey: string) =>
    api.get<{ items: CinemaCategory[] }>(`/api/v1/cinema/sources/${encodeURIComponent(sourceKey)}/categories`),
  latest: (sourceKey: string, opts: { typeId?: number; page?: number } = {}) => {
    const p = new URLSearchParams()
    if (opts.typeId && opts.typeId > 0) p.set('typeId', String(opts.typeId))
    if (opts.page && opts.page > 1) p.set('page', String(opts.page))
    const qs = p.toString()
    return api.get<CinemaPageResult>(
      `/api/v1/cinema/sources/${encodeURIComponent(sourceKey)}/latest${qs ? '?' + qs : ''}`,
    )
  },
  search: (q: string, sources?: string[]) => {
    const p = new URLSearchParams({ q })
    if (sources && sources.length > 0) p.set('sources', sources.join(','))
    return api.get<CinemaSearchResponse>(`/api/v1/cinema/search?${p.toString()}`)
  },
  detail: (sourceKey: string, vodId: string) =>
    api.get<CinemaVodDetail>(
      `/api/v1/cinema/sources/${encodeURIComponent(sourceKey)}/items/${encodeURIComponent(vodId)}`,
    ),
  doubanTags: (type: 'movie' | 'tv') =>
    api.get<{ type: string; tags: string[] }>(`/api/v1/cinema/douban/tags?type=${type}`),
  doubanDiscover: (opts: {
    type: 'movie' | 'tv'
    tag: string
    sort: 'recommend' | 'time' | 'rank'
    page: number
    limit?: number
  }) => {
    const p = new URLSearchParams({
      type: opts.type,
      tag: opts.tag,
      sort: opts.sort,
      page: String(opts.page),
      limit: String(opts.limit ?? 20),
    })
    return api.get<DoubanDiscoverPage>(`/api/v1/cinema/douban/discover?${p.toString()}`)
  },
  tmdbDetail: (type: 'movie' | 'tv', tmdbId: number) =>
    api.get<TmdbDetail>(`/api/v1/cinema/tmdb/${type}/${tmdbId}`),
  tmdbGenres: (type: 'movie' | 'tv') =>
    api.get<{ type: string; genres: TmdbGenre[] }>(`/api/v1/cinema/tmdb/genres?type=${type}`),
  tmdbDiscover: (opts: {
    type: 'movie' | 'tv'
    feed: string
    genre?: number | null
    year?: number | null
    sort?: string
    page?: number
  }) => {
    const p = new URLSearchParams({
      type: opts.type,
      feed: opts.feed,
      sort: opts.sort ?? 'popularity',
      page: String(opts.page ?? 1),
    })
    if (opts.genre && opts.genre > 0) p.set('genre', String(opts.genre))
    if (opts.year && opts.year >= 1900) p.set('year', String(opts.year))
    return api.get<TmdbDiscoverPage>(`/api/v1/cinema/tmdb/discover?${p.toString()}`)
  },

  adminListSources: () => api.get<{ items: AdminCinemaSource[] }>('/api/v1/admin/cinema/sources'),
  adminCreateSource: (input: AdminCinemaSourceInput) =>
    api.post<AdminCinemaSource>('/api/v1/admin/cinema/sources', input),
  adminUpdateSource: (id: string, input: AdminCinemaSourceInput) =>
    api.put<AdminCinemaSource>(`/api/v1/admin/cinema/sources/${encodeURIComponent(id)}`, input),
  adminDeleteSource: (id: string) =>
    api.delete<void>(`/api/v1/admin/cinema/sources/${encodeURIComponent(id)}`),
  adminImportMoonTv: (mode: 'merge' | 'replace', config: unknown) =>
    api.post<MoonTvImportResult>('/api/v1/admin/cinema/sources/import-moontv', { mode, config }),
  adminExportMoonTv: () => api.get<MoonTvExport>('/api/v1/admin/cinema/sources/export-moontv'),
  adminImportSubscription: (input: {
    url?: string
    rawText?: string
    mode: 'merge' | 'replace'
    dryRun: boolean
  }) => api.post<CinemaSubscriptionImportResult>('/api/v1/admin/cinema/sources/import-subscription', input),
  adminCheckSource: (id: string) =>
    api.post<AdminCinemaSource>(`/api/v1/admin/cinema/sources/${encodeURIComponent(id)}/check`),
  adminCheckAllSources: () =>
    api.post<{ items: AdminCinemaSource[] }>('/api/v1/admin/cinema/sources/check-all'),

  hlsPlaylistUrl: (sourceKey: string, vodId: string, line: number, ep: number, adFilter = true) => {
    const p = new URLSearchParams({
      sourceKey,
      vodId,
      line: String(line),
      ep: String(ep),
      adFilter: adFilter ? 'true' : 'false',
    })
    return `/api/v1/cinema/hls/playlist?${p.toString()}`
  },
  listProgress: (limit: number) =>
    api.get<CinemaProgressSnapshot[]>(`/api/v1/me/cinema-progress?limit=${limit}`),
  getProgressItem: async (sourceKey: string, vodId: string): Promise<CinemaProgressSnapshot | null> => {
    const p = new URLSearchParams({ sourceKey, vodId })
    const res = await api.get<CinemaProgressSnapshot | undefined>(`/api/v1/me/cinema-progress/item?${p.toString()}`)
    return res ?? null
  },
  saveProgress: (input: CinemaProgressSaveInput) =>
    api.put<CinemaProgressSnapshot>('/api/v1/me/cinema-progress', input),
  deleteProgressItem: (sourceKey: string, vodId: string) => {
    const p = new URLSearchParams({ sourceKey, vodId })
    return api.delete<void>(`/api/v1/me/cinema-progress/item?${p.toString()}`)
  },
  addFavorite: (sourceKey: string, vodId: string, title?: string, coverUrl?: string | null) => {
    const p = new URLSearchParams({ sourceKey, vodId })
    if (title) p.set('title', title)
    if (coverUrl) p.set('coverUrl', coverUrl)
    return api.put<void>(`/api/v1/me/favorites/cinema?${p.toString()}`)
  },
  removeFavorite: (sourceKey: string, vodId: string) => {
    const p = new URLSearchParams({ sourceKey, vodId })
    return api.delete<void>(`/api/v1/me/favorites/cinema?${p.toString()}`)
  },
  setFavoriteStatus: (
    sourceKey: string,
    vodId: string,
    status: 'WATCHING' | 'COMPLETED',
    title?: string,
    coverUrl?: string | null,
  ) => {
    const p = new URLSearchParams({ sourceKey, vodId, status })
    if (title) p.set('title', title)
    if (coverUrl) p.set('coverUrl', coverUrl)
    return api.put<{ status: string }>(`/api/v1/me/favorites/cinema/status?${p.toString()}`)
  },
}
