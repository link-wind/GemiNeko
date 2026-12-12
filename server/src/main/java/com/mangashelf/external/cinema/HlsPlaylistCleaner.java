package com.mangashelf.external.cinema;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HLS（.m3u8）纯文本清单解析、绝对 URL 重写与保守广告切片清洗器：
 * - 零视频分片中转：所有媒体分片、#EXT-X-KEY、#EXT-X-MAP 与 #EXT-X-MEDIA URI 均重写为绝对上游地址；
 * - Master Playlist 的 #EXT-X-STREAM-INF 子清单经回调重写为站内受签名端点；
 * - 严格遵守 RFC 8216 §5.2：当移除中间广告段导致无显式 IV= 的 AES-128 / SAMPLE-AES 分片序列号偏移时，
 *   自动按原始媒体序列号补齐显式 IV=0x...，防止解密密钥偏移引发花屏或 MEDIA_ERROR；
 * - 清洗规则保守：仅剔除显式 SCTE-35（CUE-OUT..CUE-IN）、广告路径段块及 ≤ 90s 的异源/异目录不连续段块；
 * - 防误删护栏：拟剔除总时长超过 40% 或导致剩余分片为 0 时自动中止过滤并回退输出完整绝对化原清单。
 */
public final class HlsPlaylistCleaner {

    private static final double MAX_AD_BLOCK_DURATION_SEC = 90.0;
    private static final double MAX_REMOVAL_RATIO = 0.40;
    private static final Pattern URI_ATTR_PATTERN = Pattern.compile("(?<=^|,|\\s)URI=\"([^\"]+)\"");
    private static final Pattern HAS_IV_PATTERN = Pattern.compile("(?i)(^|,)\\s*IV=");
    private static final Pattern ENCRYPTED_KEY_PATTERN = Pattern.compile("(?i)METHOD=(AES-128|SAMPLE-AES)");
    private static final Pattern AD_PATH_PATTERN = Pattern.compile(
            "(?i)(^|/)(ad|ads|advert|adv|guanggao)(/|\\.|$)|([_-](ad|ads|advert)[_-])|([_-]ad\\.(ts|m4s|mp4)$)");

    public record CleanResult(
            String playlist,
            boolean isMaster,
            int removedSegments,
            double removedDurationSec,
            boolean guardAborted) {
    }

    private record Segment(
            long origSeq,
            String extinfLine,
            double durationSec,
            List<String> extraTags,
            String keyLine,
            String mapLine,
            String resolvedUri,
            String hostAndDir,
            boolean scteAd,
            boolean explicitAdPath) {
    }

    private static final class Block {
        final List<Segment> segments = new ArrayList<>();
        double totalDuration = 0.0;
        boolean hasExplicitAdPath = false;

        void add(Segment s) {
            segments.add(s);
            totalDuration += s.durationSec();
            if (s.explicitAdPath()) {
                hasExplicitAdPath = true;
            }
        }

        String primarySignature() {
            Map<String, Double> bySig = new LinkedHashMap<>();
            for (Segment s : segments) {
                bySig.merge(s.hostAndDir(), Math.max(s.durationSec(), 0.1), Double::sum);
            }
            String best = "";
            double max = -1.0;
            for (var e : bySig.entrySet()) {
                if (e.getValue() > max) {
                    max = e.getValue();
                    best = e.getKey();
                }
            }
            return best;
        }
    }

    private HlsPlaylistCleaner() {
    }

    public static CleanResult clean(String rawPlaylist,
                                    URI baseUri,
                                    boolean adFilter,
                                    Function<URI, String> variantUrlRewriter) {
        String normalized = stripBom(rawPlaylist);
        String[] rawLines = normalized.split("\\r?\\n");
        if (isMasterPlaylist(rawLines)) {
            return rewriteMaster(rawLines, baseUri, variantUrlRewriter);
        }
        return cleanMediaPlaylist(rawLines, baseUri, adFilter);
    }

    private static boolean isMasterPlaylist(String[] lines) {
        for (String raw : lines) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-STREAM-INF:") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF:")) {
                return true;
            }
        }
        return false;
    }

    private static CleanResult rewriteMaster(String[] lines, URI baseUri, Function<URI, String> variantUrlRewriter) {
        StringBuilder out = new StringBuilder(lines.length * 48);
        String pendingStreamInf = null;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingStreamInf = line;
                continue;
            }
            if (line.startsWith("#EXT-X-MEDIA:") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF:")) {
                out.append(resolveUriAttributes(line, baseUri)).append('\n');
                pendingStreamInf = null;
                continue;
            }
            if (line.startsWith("#")) {
                out.append(line).append('\n');
                continue;
            }
            URI resolved = resolveAbsolute(baseUri, line);
            if (pendingStreamInf != null) {
                if (resolved != null && variantUrlRewriter != null) {
                    String rewritten = variantUrlRewriter.apply(resolved);
                    if (rewritten != null && !rewritten.isBlank()) {
                        out.append(pendingStreamInf).append('\n');
                        out.append(rewritten).append('\n');
                    }
                } else if (resolved != null) {
                    out.append(pendingStreamInf).append('\n');
                    out.append(resolved).append('\n');
                }
                pendingStreamInf = null;
            } else {
                out.append(resolved != null ? resolved.toString() : line).append('\n');
            }
        }
        return new CleanResult(out.toString(), true, 0, 0.0, false);
    }

    private static CleanResult cleanMediaPlaylist(String[] lines, URI baseUri, boolean adFilter) {
        List<String> headerTags = new ArrayList<>();
        List<Block> blocks = new ArrayList<>();
        Block currentBlock = new Block();

        boolean seenSegmentArea = false;
        boolean hasEndList = false;
        boolean inCueOut = false;
        long baseMediaSequence = 0L;
        long nextOrigSeq = 0L;

        String activeKeyLine = null;
        String activeMapLine = null;
        String pendingExtinf = null;
        double pendingDuration = 0.0;
        List<String> pendingExtras = new ArrayList<>();

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-ENDLIST")) {
                hasEndList = true;
                continue;
            }
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:") && !seenSegmentArea) {
                baseMediaSequence = parseNonNegativeLong(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()), 0L);
                nextOrigSeq = baseMediaSequence;
                headerTags.add(line);
                continue;
            }
            if (line.startsWith("#EXT-X-CUE-OUT")) {
                inCueOut = true;
                seenSegmentArea = true;
                continue;
            }
            if (line.startsWith("#EXT-X-CUE-IN")) {
                inCueOut = false;
                seenSegmentArea = true;
                continue;
            }
            if (line.startsWith("#EXT-X-DISCONTINUITY") && !line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE")) {
                seenSegmentArea = true;
                if (!currentBlock.segments.isEmpty()) {
                    blocks.add(currentBlock);
                    currentBlock = new Block();
                }
                continue;
            }
            if (line.startsWith("#EXT-X-KEY:")) {
                activeKeyLine = resolveUriAttributes(line, baseUri);
                continue;
            }
            if (line.startsWith("#EXT-X-MAP:")) {
                activeMapLine = resolveUriAttributes(line, baseUri);
                continue;
            }
            if (line.startsWith("#EXTINF:")) {
                seenSegmentArea = true;
                pendingExtinf = line;
                pendingDuration = parseExtinfDuration(line);
                continue;
            }
            if (line.startsWith("#")) {
                if (!seenSegmentArea) {
                    headerTags.add(resolveUriAttributes(line, baseUri));
                } else {
                    pendingExtras.add(resolveUriAttributes(line, baseUri));
                }
                continue;
            }

            // 媒体分片 URI 行
            seenSegmentArea = true;
            URI resolved = resolveAbsolute(baseUri, line);
            String resolvedStr = resolved != null ? resolved.toString() : line;
            String sig = hostAndDirSignature(resolved);
            boolean explicitAd = isExplicitAdPath(resolved != null ? resolved.getPath() : line);

            String extinf = pendingExtinf != null ? pendingExtinf : "#EXTINF:0,";
            currentBlock.add(new Segment(
                    nextOrigSeq++,
                    extinf,
                    pendingDuration,
                    List.copyOf(pendingExtras),
                    activeKeyLine,
                    activeMapLine,
                    resolvedStr,
                    sig,
                    inCueOut,
                    explicitAd));
            pendingExtinf = null;
            pendingDuration = 0.0;
            pendingExtras.clear();
        }

        if (!currentBlock.segments.isEmpty()) {
            blocks.add(currentBlock);
        }

        // 计算全局总时长与主内容签名（仅在多块场景启用异源短块识别）
        double totalDuration = 0.0;
        int totalSegments = 0;
        Map<String, Double> durationBySig = new LinkedHashMap<>();
        for (Block b : blocks) {
            totalDuration += b.totalDuration;
            totalSegments += b.segments.size();
            for (Segment s : b.segments) {
                durationBySig.merge(s.hostAndDir(), Math.max(s.durationSec(), 0.1), Double::sum);
            }
        }

        String dominantSig = null;
        double dominantDuration = 0.0;
        for (var e : durationBySig.entrySet()) {
            if (e.getValue() > dominantDuration) {
                dominantDuration = e.getValue();
                dominantSig = e.getKey();
            }
        }
        boolean hasClearDominant = dominantSig != null
                && !dominantSig.isEmpty()
                && totalDuration > 0.0
                && dominantDuration > totalDuration * 0.50;

        boolean hasNonAdPathBlock = blocks.stream().anyMatch(b -> !b.hasExplicitAdPath);

        List<List<Segment>> filteredBlocks = new ArrayList<>();
        int removedSegments = 0;
        double removedDuration = 0.0;

        for (Block block : blocks) {
            boolean dropWholeBlock = false;
            if (adFilter && blocks.size() >= 2) {
                if (block.hasExplicitAdPath && hasNonAdPathBlock) {
                    dropWholeBlock = true;
                } else if (hasClearDominant) {
                    String blockSig = block.primarySignature();
                    if (!blockSig.equals(dominantSig) && block.totalDuration <= MAX_AD_BLOCK_DURATION_SEC) {
                        dropWholeBlock = true;
                    }
                }
            }
            if (dropWholeBlock) {
                removedSegments += block.segments.size();
                removedDuration += block.totalDuration;
                continue;
            }
            List<Segment> kept = new ArrayList<>(block.segments.size());
            for (Segment seg : block.segments) {
                if (adFilter && seg.scteAd()) {
                    removedSegments++;
                    removedDuration += seg.durationSec();
                } else {
                    kept.add(seg);
                }
            }
            if (!kept.isEmpty()) {
                filteredBlocks.add(kept);
            }
        }

        int keptSegments = totalSegments - removedSegments;
        boolean guardAborted = false;
        if (adFilter && removedSegments > 0) {
            boolean exceedsRatio = totalDuration > 0.0 && (removedDuration > totalDuration * MAX_REMOVAL_RATIO);
            if (keptSegments <= 0 || exceedsRatio) {
                guardAborted = true;
                removedSegments = 0;
                removedDuration = 0.0;
                filteredBlocks = new ArrayList<>(blocks.size());
                for (Block b : blocks) {
                    filteredBlocks.add(b.segments);
                }
            }
        }

        String rebuilt = buildMediaPlaylist(headerTags, filteredBlocks, baseMediaSequence, hasEndList);
        return new CleanResult(rebuilt, false, removedSegments, removedDuration, guardAborted);
    }

    private static String buildMediaPlaylist(List<String> headerTags,
                                             List<List<Segment>> keptBlocks,
                                             long baseMediaSequence,
                                             boolean hasEndList) {
        StringBuilder out = new StringBuilder(4096);
        boolean hasExtM3u = false;
        for (String h : headerTags) {
            if ("#EXTM3U".equals(h)) {
                hasExtM3u = true;
            }
            out.append(h).append('\n');
        }
        if (!hasExtM3u) {
            out.insert(0, "#EXTM3U\n");
        }

        long outSeq = baseMediaSequence;
        String emittedKey = null;
        String emittedMap = null;
        for (int bi = 0; bi < keptBlocks.size(); bi++) {
            if (bi > 0) {
                out.append("#EXT-X-DISCONTINUITY\n");
                // RFC 8216：跨越 DISCONTINUITY 后需要重新声明 fMP4 初始化段
                emittedMap = null;
            }
            for (Segment seg : keptBlocks.get(bi)) {
                String desiredKey = effectiveKeyLineForSegment(seg.keyLine(), seg.origSeq(), outSeq);
                if (!Objects.equals(emittedKey, desiredKey)) {
                    if (desiredKey != null) {
                        out.append(desiredKey).append('\n');
                    } else if (emittedKey != null) {
                        out.append("#EXT-X-KEY:METHOD=NONE\n");
                    }
                    emittedKey = desiredKey;
                }
                if (!Objects.equals(emittedMap, seg.mapLine()) && seg.mapLine() != null) {
                    out.append(seg.mapLine()).append('\n');
                    emittedMap = seg.mapLine();
                }
                for (String extra : seg.extraTags()) {
                    out.append(extra).append('\n');
                }
                out.append(seg.extinfLine()).append('\n');
                out.append(seg.resolvedUri()).append('\n');
                outSeq++;
            }
        }
        if (hasEndList) {
            out.append("#EXT-X-ENDLIST\n");
        }
        return out.toString();
    }

    /**
     * RFC 8216 §5.2：当加密密钥未显式声明 IV= 且因剔除前序广告段导致当前输出序列号 outSeq != origSeq 时，
     * 为该分片动态追加显式 128-bit 十六进制 IV（等于原始媒体序列号），确保 hls.js / Safari 正常解密。
     */
    private static String effectiveKeyLineForSegment(String keyLine, long origSeq, long outSeq) {
        if (keyLine == null || origSeq == outSeq) {
            return keyLine;
        }
        if (!ENCRYPTED_KEY_PATTERN.matcher(keyLine).find()) {
            return keyLine;
        }
        if (HAS_IV_PATTERN.matcher(keyLine).find()) {
            return keyLine;
        }
        return keyLine + ",IV=0x" + String.format(Locale.ROOT, "%032x", origSeq);
    }

    static String resolveUriAttributes(String tagLine, URI baseUri) {
        if (baseUri == null || !tagLine.contains("URI=\"")) {
            return tagLine;
        }
        Matcher m = URI_ATTR_PATTERN.matcher(tagLine);
        StringBuilder sb = new StringBuilder(tagLine.length() + 32);
        while (m.find()) {
            String rawUri = m.group(1);
            URI resolved = resolveAbsolute(baseUri, rawUri);
            String replacement = "URI=\"" + (resolved != null ? resolved.toString() : rawUri) + "\"";
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    static URI resolveAbsolute(URI baseUri, String ref) {
        if (ref == null || ref.isBlank()) {
            return null;
        }
        String trimmed = ref.trim();
        URI candidate = tryCreateUri(trimmed);
        if (candidate == null) {
            String encoded = trimmed.replace(" ", "%20").replace("[", "%5B").replace("]", "%5D");
            candidate = tryCreateUri(encoded);
        }
        if (candidate == null) {
            return null;
        }
        try {
            URI resolved = candidate.isAbsolute() ? candidate : (baseUri != null ? baseUri.resolve(candidate) : null);
            if (resolved == null) {
                return null;
            }
            String scheme = resolved.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return null;
            }
            return resolved;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static URI tryCreateUri(String raw) {
        try {
            return URI.create(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static long parseNonNegativeLong(String raw, long fallback) {
        try {
            long v = Long.parseLong(raw.trim());
            return v >= 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static double parseExtinfDuration(String extinfLine) {
        int colon = extinfLine.indexOf(':');
        if (colon < 0) {
            return 0.0;
        }
        int comma = extinfLine.indexOf(',', colon + 1);
        String num = (comma >= 0 ? extinfLine.substring(colon + 1, comma) : extinfLine.substring(colon + 1)).trim();
        try {
            double v = Double.parseDouble(num);
            return Double.isFinite(v) && v >= 0 ? v : 0.0;
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private static String hostAndDirSignature(URI uri) {
        if (uri == null || uri.getHost() == null) {
            return "";
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String path = uri.getPath() == null ? "/" : uri.getPath();
        int slash = path.lastIndexOf('/');
        String dir = slash >= 0 ? path.substring(0, slash + 1) : "/";
        return host + dir;
    }

    private static boolean isExplicitAdPath(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        return AD_PATH_PATTERN.matcher(path).find();
    }

    private static String stripBom(String text) {
        if (text == null) {
            return "";
        }
        return (!text.isEmpty() && text.charAt(0) == '\uFEFF') ? text.substring(1) : text;
    }
}
