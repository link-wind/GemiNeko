import type { CinemaProgressSnapshot } from '../api'

const PROGRESS_STORAGE_KEY = 'ms-cinema-progress:v1'
const MAX_PROGRESS_ENTRIES = 100

interface LocalProgressEntry {
  key: string
  sourceKey: string
  vodId: string
  title: string
  lineIndex: number
  ordinal: number
  positionMs: number
  coverUrl?: string | null
  episodeLabel?: string | null
  durationMs?: number | null
  updatedAt: number
}

function readLocalProgressMap(): Record<string, LocalProgressEntry> {
  try {
    const raw = localStorage.getItem(PROGRESS_STORAGE_KEY)
    if (!raw) return {}
    const parsed = JSON.parse(raw)
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : {}
  } catch {
    return {}
  }
}

export function loadLocalProgress(sourceKey: string, vodId: string): LocalProgressEntry | null {
  const map = readLocalProgressMap()
  const entry = map[`${sourceKey}:${vodId}`]
  if (!entry || typeof entry !== 'object') return null
  return entry
}

/** 详情与播放统一按时间选择续播记录，避免主按钮与实际开播集数不一致。 */
export function latestProgress(sourceKey: string, vodId: string, server?: CinemaProgressSnapshot | null) {
  const local = loadLocalProgress(sourceKey, vodId)
  const serverTime = server?.updatedAt ? Date.parse(server.updatedAt) : 0
  return server && (!local || serverTime >= (local.updatedAt ?? 0)) ? server : local
}

export function saveLocalProgress(entry: LocalProgressEntry): void {
  try {
    const map = readLocalProgressMap()
    map[entry.key] = entry
    const keys = Object.keys(map)
    if (keys.length > MAX_PROGRESS_ENTRIES) {
      keys
        .sort((a, b) => (map[a]?.updatedAt ?? 0) - (map[b]?.updatedAt ?? 0))
        .slice(0, keys.length - MAX_PROGRESS_ENTRIES)
        .forEach(k => { delete map[k] })
    }
    localStorage.setItem(PROGRESS_STORAGE_KEY, JSON.stringify(map))
  } catch {
    // 无痕或受限环境下忽略本地进度写入
  }
}

// 旧版记录只有集数和播放位置，缺少封面和时长时保留续播入口。
export function listLocalProgress(limit: number): LocalProgressEntry[] {
  return Object.values(readLocalProgressMap())
    .filter(item => item && typeof item.sourceKey === 'string' && item.sourceKey
      && typeof item.vodId === 'string' && item.vodId && typeof item.title === 'string'
      && Number.isFinite(item.positionMs) && item.positionMs >= 0
      && Number.isInteger(item.ordinal) && item.ordinal > 0 && Number.isFinite(item.updatedAt)
      && (item.coverUrl == null || typeof item.coverUrl === 'string')
      && (item.episodeLabel == null || typeof item.episodeLabel === 'string'))
    .sort((a, b) => b.updatedAt - a.updatedAt)
    .slice(0, limit)
}
