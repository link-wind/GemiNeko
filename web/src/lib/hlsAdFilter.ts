import type { HlsConfig, LoaderCallbacks, LoaderConfiguration, LoaderContext, PlaylistLoaderConstructor } from 'hls.js'

const MAX_AD_BLOCK_DURATION_SEC = 90.0
const MAX_REMOVAL_RATIO = 0.40
const HAS_IV_PATTERN = /(^|,)\s*IV=/i
const ENCRYPTED_KEY_PATTERN = /METHOD=(AES-128|SAMPLE-AES)/i
const AD_PATH_PATTERN = /(^|\/)(ad|ads|advert|adv|guanggao)(\/|\.|$)|([_-](ad|ads|advert)[_-])|([_-]ad\.(ts|m4s|mp4)$)/i

export interface HlsAdCleanStats {
  removedSegments: number
  removedDurationSec: number
  guardAborted: boolean
}

export interface HlsAdCleanResult extends HlsAdCleanStats {
  playlist: string
  isMaster: boolean
}

interface Segment {
  origSeq: number
  extinfLine: string
  durationSec: number
  extraTags: string[]
  keyLine: string | null
  mapLine: string | null
  rawUriLine: string
  hostAndDir: string
  scteAd: boolean
  explicitAdPath: boolean
}

interface Block {
  segments: Segment[]
  totalDuration: number
  hasExplicitAdPath: boolean
}

function stripBom(input: string): string {
  return input.charCodeAt(0) === 0xfeff ? input.slice(1) : input
}

function parseExtinfDuration(line: string): number {
  const comma = line.indexOf(',')
  const raw = (comma > 8 ? line.slice(8, comma) : line.slice(8)).trim()
  const val = Number.parseFloat(raw)
  return Number.isFinite(val) && val > 0 ? val : 0
}

function resolveUrlSafe(baseUrl: string, ref: string): URL | null {
  try {
    return baseUrl ? new URL(ref, baseUrl) : new URL(ref)
  } catch {
    return null
  }
}

function hostAndDirSignature(url: URL | null, fallbackRef: string): string {
  if (!url) {
    const slash = fallbackRef.lastIndexOf('/')
    return slash >= 0 ? fallbackRef.slice(0, slash + 1) : ''
  }
  const path = url.pathname || '/'
  const slash = path.lastIndexOf('/')
  const dir = slash >= 0 ? path.slice(0, slash + 1) : '/'
  return `${url.host.toLowerCase()}${dir}`
}

function blockPrimarySignature(block: Block): string {
  const bySig = new Map<string, number>()
  for (const s of block.segments) {
    bySig.set(s.hostAndDir, (bySig.get(s.hostAndDir) ?? 0) + Math.max(s.durationSec, 0.1))
  }
  let best = ''
  let max = -1
  for (const [sig, dur] of bySig) {
    if (dur > max) {
      max = dur
      best = sig
    }
  }
  return best
}

function effectiveKeyLineForSegment(keyLine: string | null, origSeq: number, outSeq: number): string | null {
  if (!keyLine || origSeq === outSeq) return keyLine
  if (!ENCRYPTED_KEY_PATTERN.test(keyLine)) return keyLine
  if (HAS_IV_PATTERN.test(keyLine)) return keyLine
  // RFC 8216 §5.2：移除广告导致输出序列号偏移时，为无显式 IV 的 AES-128 分片补齐原始序列号 IV，防花屏/解密错位
  return `${keyLine},IV=0x${origSeq.toString(16).padStart(32, '0')}`
}

/**
 * 浏览器端 HLS (.m3u8) 纯文本广告切片清洗器（与后端 HlsPlaylistCleaner 规则同源）：
 * - Master Playlist 原样透传，由 hls.js 选择码率后再对子 Media Playlist 执行清洗；
 * - 零剔除或触发 40% 防误删护栏时原样返回清单，避免改动健康流。
 */
export function cleanHlsPlaylist(rawPlaylist: string, baseUrl: string): HlsAdCleanResult {
  const normalized = stripBom(rawPlaylist)
  const rawLines = normalized.split(/\r?\n/)

  for (const raw of rawLines) {
    const line = raw.trim()
    if (line.startsWith('#EXT-X-STREAM-INF:') || line.startsWith('#EXT-X-I-FRAME-STREAM-INF:')) {
      return { playlist: rawPlaylist, isMaster: true, removedSegments: 0, removedDurationSec: 0, guardAborted: false }
    }
  }

  const headerTags: string[] = []
  const blocks: Block[] = []
  let currentBlock: Block = { segments: [], totalDuration: 0, hasExplicitAdPath: false }

  let seenSegmentArea = false
  let hasEndList = false
  let inCueOut = false
  let baseMediaSequence = 0
  let nextOrigSeq = 0

  let activeKeyLine: string | null = null
  let activeMapLine: string | null = null
  let pendingExtinf: string | null = null
  let pendingDuration = 0
  let pendingExtras: string[] = []

  for (const raw of rawLines) {
    const line = raw.trim()
    if (!line) continue
    if (line.startsWith('#EXT-X-ENDLIST')) {
      hasEndList = true
      continue
    }
    if (line.startsWith('#EXT-X-MEDIA-SEQUENCE:') && !seenSegmentArea) {
      const seq = Number.parseInt(line.slice('#EXT-X-MEDIA-SEQUENCE:'.length).trim(), 10)
      baseMediaSequence = Number.isFinite(seq) && seq >= 0 ? seq : 0
      nextOrigSeq = baseMediaSequence
      headerTags.push(line)
      continue
    }
    if (line.startsWith('#EXT-X-CUE-OUT')) {
      inCueOut = true
      seenSegmentArea = true
      continue
    }
    if (line.startsWith('#EXT-X-CUE-IN')) {
      inCueOut = false
      seenSegmentArea = true
      continue
    }
    if (line.startsWith('#EXT-X-DISCONTINUITY') && !line.startsWith('#EXT-X-DISCONTINUITY-SEQUENCE')) {
      seenSegmentArea = true
      if (currentBlock.segments.length > 0) {
        blocks.push(currentBlock)
        currentBlock = { segments: [], totalDuration: 0, hasExplicitAdPath: false }
      }
      continue
    }
    if (line.startsWith('#EXT-X-KEY:')) {
      activeKeyLine = line
      continue
    }
    if (line.startsWith('#EXT-X-MAP:')) {
      activeMapLine = line
      continue
    }
    if (line.startsWith('#EXTINF:')) {
      seenSegmentArea = true
      pendingExtinf = line
      pendingDuration = parseExtinfDuration(line)
      continue
    }
    if (line.startsWith('#')) {
      if (!seenSegmentArea) headerTags.push(line)
      else pendingExtras.push(line)
      continue
    }

    // 媒体分片 URI 行（保留相对/绝对原写法，由 hls.js 按真实清单基址解析）
    seenSegmentArea = true
    const resolved = resolveUrlSafe(baseUrl, line)
    const sig = hostAndDirSignature(resolved, line)
    const pathForCheck = resolved ? resolved.pathname : line
    const explicitAd = AD_PATH_PATTERN.test(pathForCheck)
    const seg: Segment = {
      origSeq: nextOrigSeq++,
      extinfLine: pendingExtinf ?? '#EXTINF:0,',
      durationSec: pendingDuration,
      extraTags: pendingExtras,
      keyLine: activeKeyLine,
      mapLine: activeMapLine,
      rawUriLine: line,
      hostAndDir: sig,
      scteAd: inCueOut,
      explicitAdPath: explicitAd,
    }
    currentBlock.segments.push(seg)
    currentBlock.totalDuration += seg.durationSec
    if (explicitAd) currentBlock.hasExplicitAdPath = true
    pendingExtinf = null
    pendingDuration = 0
    pendingExtras = []
  }

  if (currentBlock.segments.length > 0) {
    blocks.push(currentBlock)
  }

  let totalDuration = 0
  let totalSegments = 0
  const durationBySig = new Map<string, number>()
  for (const b of blocks) {
    totalDuration += b.totalDuration
    totalSegments += b.segments.length
    for (const s of b.segments) {
      durationBySig.set(s.hostAndDir, (durationBySig.get(s.hostAndDir) ?? 0) + Math.max(s.durationSec, 0.1))
    }
  }

  let dominantSig = ''
  let dominantDuration = 0
  for (const [sig, dur] of durationBySig) {
    if (dur > dominantDuration) {
      dominantDuration = dur
      dominantSig = sig
    }
  }
  const hasClearDominant = Boolean(dominantSig) && totalDuration > 0 && dominantDuration > totalDuration * 0.50
  const hasNonAdPathBlock = blocks.some(b => !b.hasExplicitAdPath)

  const filteredBlocks: Segment[][] = []
  let removedSegments = 0
  let removedDuration = 0

  for (const block of blocks) {
    let dropWholeBlock = false
    if (blocks.length >= 2) {
      if (block.hasExplicitAdPath && hasNonAdPathBlock) {
        dropWholeBlock = true
      } else if (hasClearDominant) {
        const blockSig = blockPrimarySignature(block)
        if (blockSig !== dominantSig && block.totalDuration <= MAX_AD_BLOCK_DURATION_SEC) {
          dropWholeBlock = true
        }
      }
    }
    if (dropWholeBlock) {
      removedSegments += block.segments.length
      removedDuration += block.totalDuration
      continue
    }
    const kept: Segment[] = []
    for (const seg of block.segments) {
      if (seg.scteAd) {
        removedSegments++
        removedDuration += seg.durationSec
      } else {
        kept.push(seg)
      }
    }
    if (kept.length > 0) filteredBlocks.push(kept)
  }

  // 无任何广告剔除时原样返回，零修改风险
  if (removedSegments === 0) {
    return { playlist: rawPlaylist, isMaster: false, removedSegments: 0, removedDurationSec: 0, guardAborted: false }
  }

  // 防误删护栏：剔除超 40% 总时长或剩 0 分片时中止清洗
  const keptSegments = totalSegments - removedSegments
  if (keptSegments <= 0 || (totalDuration > 0 && removedDuration > totalDuration * MAX_REMOVAL_RATIO)) {
    return { playlist: rawPlaylist, isMaster: false, removedSegments: 0, removedDurationSec: 0, guardAborted: true }
  }

  // 重建清洗后的媒体清单
  const out: string[] = []
  let hasExtM3u = false
  for (const h of headerTags) {
    if (h === '#EXTM3U') hasExtM3u = true
    out.push(h)
  }
  if (!hasExtM3u) out.unshift('#EXTM3U')

  let outSeq = baseMediaSequence
  let emittedKey: string | null = null
  let emittedMap: string | null = null

  for (let bi = 0; bi < filteredBlocks.length; bi++) {
    if (bi > 0) {
      out.push('#EXT-X-DISCONTINUITY')
      emittedMap = null
    }
    for (const seg of filteredBlocks[bi]) {
      const desiredKey = effectiveKeyLineForSegment(seg.keyLine, seg.origSeq, outSeq)
      if (emittedKey !== desiredKey) {
        if (desiredKey !== null) out.push(desiredKey)
        else if (emittedKey !== null) out.push('#EXT-X-KEY:METHOD=NONE')
        emittedKey = desiredKey
      }
      if (emittedMap !== seg.mapLine && seg.mapLine !== null) {
        out.push(seg.mapLine)
        emittedMap = seg.mapLine
      }
      for (const extra of seg.extraTags) {
        out.push(extra)
      }
      out.push(seg.extinfLine)
      out.push(seg.rawUriLine)
      outSeq++
    }
  }
  if (hasEndList) out.push('#EXT-X-ENDLIST')

  return {
    playlist: out.join('\n') + '\n',
    isMaster: false,
    removedSegments,
    removedDurationSec: Math.round(removedDuration),
    guardAborted: false,
  }
}

/**
 * 构造 hls.js 自定义 Playlist Loader（pLoader）：
 * 仅拦截 .m3u8 文本清单，在浏览器内存就地剔除广告切片；不中转任何视频分片。
 */
export function createAdFilterPlaylistLoader(
  BaseLoader: HlsConfig['loader'],
  onCleaned?: (stats: HlsAdCleanStats) => void,
): PlaylistLoaderConstructor {
  class AdFilterPlaylistLoader extends BaseLoader {
    override load(
      context: LoaderContext,
      config: LoaderConfiguration,
      callbacks: LoaderCallbacks<LoaderContext>,
    ): void {
      const origSuccess = callbacks.onSuccess
      const wrappedCallbacks: LoaderCallbacks<LoaderContext> = {
        ...callbacks,
        onSuccess: (response, stats, ctx, networkDetails) => {
          if (typeof response.data === 'string' && stripBom(response.data).trimStart().startsWith('#EXTM3U')) {
            try {
              const cleaned = cleanHlsPlaylist(response.data, response.url || ctx.url)
              if (!cleaned.isMaster) {
                onCleaned?.({
                  removedSegments: cleaned.removedSegments,
                  removedDurationSec: cleaned.removedDurationSec,
                  guardAborted: cleaned.guardAborted,
                })
              }
              origSuccess({ ...response, data: cleaned.playlist }, stats, ctx, networkDetails)
              return
            } catch {
              // 清洗异常时安全回退原始清单文本
            }
          }
          origSuccess(response, stats, ctx, networkDetails)
        },
      }
      super.load(context, config, wrappedCallbacks)
    }
  }
  return AdFilterPlaylistLoader as unknown as PlaylistLoaderConstructor
}
