package com.mangashelf.external.anime;

import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Bangumi / AniList 无状态解析与标题相似度匹配工具：
 * 负责标题归一化、字符二元组 Jaccard 相似度、季度号识别、Bangumi v0 Infobox 解析、
 * bangumi-data 首播时刻解析、AniList 高清图匹配与图片域名 SSRF 白名单校验。
 */
final class BangumiTitleMatcher {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");
    private static final Pattern SEASON_CODE = Pattern.compile("^(\\d{4})Q([1-4])$");
    private static final Pattern SEASON_NUMBER =
            Pattern.compile("(?i)(?:第\\s*([一二三四五六七八九十0-9]+)\\s*[季期部]|season\\s*([0-9]+))");
    private static final Pattern TIME_PATTERN = Pattern.compile("(?<!\\d)(\\d{1,2})[:：](\\d{2})(?!\\d)");
    private static final Pattern JAPANESE_KANA = Pattern.compile("[\\u3040-\\u30FF]");

    private BangumiTitleMatcher() {}

    /** 仅允许 AniList CDN 与 Bangumi 图床的 HTTPS 公开地址，杜绝 SSRF。 */
    static boolean isAllowedMediaImageUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return false;
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (Exception e) {
            return false;
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return host.equals("s4.anilist.co")
                || host.endsWith(".anilist.co")
                || host.equals("lain.bgm.tv");
    }

    /** 标题归一化：小写、去括号注释、去标点空白、去季/期/season 后缀（两侧同规则）。 */
    static String normalizeTitle(String s) {
        if (s == null) return "";
        String v = s.toLowerCase(Locale.ROOT);
        v = v.replaceAll("（[^）]*）|\\([^)]*\\)|\\[[^]]*]|【[^】]*】", "");
        v = v.replaceAll("[\\s\\p{P}]", "");
        v = v.replaceAll("第[一二三四五六七八九十百0-9]+[季期部篇话集]", "");
        v = v.replaceAll("season[0-9]+", "");
        v = v.replaceAll("(tv|ova|oad|剧场版|完结|全集)$", "");
        return v;
    }

    /** 字符二元组 Jaccard 相似度（对中文短标题稳定，无需分词）。 */
    static double bigramSimilarity(String a, String b) {
        Set<String> sa = bigrams(a);
        Set<String> sb = bigrams(b);
        if (sa.isEmpty() || sb.isEmpty()) return 0;
        Set<String> inter = new HashSet<>(sa);
        inter.retainAll(sb);
        Set<String> union = new HashSet<>(sa);
        union.addAll(sb);
        return inter.size() / (double) union.size();
    }

    private static Set<String> bigrams(String s) {
        Set<String> out = new HashSet<>();
        for (int i = 0; i + 1 < s.length(); i++) {
            out.add(s.substring(i, i + 2));
        }
        return out;
    }

    static double titleMatchScore(String a, String b) {
        String na = normalizeTitle(a);
        String nb = normalizeTitle(b);
        if (na.length() < 2 || nb.length() < 2) {
            return 0;
        }
        if (na.equals(nb)) {
            return 1.0;
        }
        if (Math.min(na.length(), nb.length()) < 4) {
            return 0;
        }
        return bigramSimilarity(na, nb);
    }

    static int extractSeasonNumber(String title) {
        if (title == null || title.isBlank()) return 0;
        var m = SEASON_NUMBER.matcher(title);
        if (!m.find()) return 0;
        String token = m.group(1) != null ? m.group(1) : m.group(2);
        return switch (token) {
            case "一", "1" -> 1;
            case "二", "2" -> 2;
            case "三", "3" -> 3;
            case "四", "4" -> 4;
            case "五", "5" -> 5;
            case "六", "6" -> 6;
            case "七", "7" -> 7;
            case "八", "8" -> 8;
            case "九", "9" -> 9;
            case "十", "10" -> 10;
            default -> {
                try {
                    yield Integer.parseInt(token);
                } catch (NumberFormatException e) {
                    yield 0;
                }
            }
        };
    }

    /** 严格标题匹配：精确归一化相等或长度≥4且二元组相似度≥0.72；季号一致优先。 */
    static BangumiService.Subject pickBestBangumiSubject(String query, List<BangumiService.Subject> candidates) {
        if (query == null || query.isBlank() || candidates == null || candidates.isEmpty()) {
            return null;
        }
        int querySeason = extractSeasonNumber(query);
        BangumiService.Subject best = null;
        double bestScore = 0;
        for (BangumiService.Subject c : candidates) {
            double rawScore = Math.max(titleMatchScore(query, c.nameCn()), titleMatchScore(query, c.name()));
            if (rawScore < 0.72) {
                continue;
            }
            int candSeason = Math.max(extractSeasonNumber(c.nameCn()), extractSeasonNumber(c.name()));
            double adjusted = rawScore;
            if (querySeason > 0 && candSeason == querySeason) {
                adjusted += 0.08;
            } else if (querySeason > 0 && candSeason > 0 && candSeason != querySeason) {
                adjusted -= 0.12;
            }
            if (adjusted > bestScore) {
                bestScore = adjusted;
                best = c;
            }
        }
        return best;
    }

    /** 从 AniList Page.media 中选出与查询标题严格匹配的高清图资源。 */
    static BangumiService.AniListMedia parseBestAniListMatch(JsonNode root, List<String> queries) {
        JsonNode mediaList = root.path("data").path("Page").path("media");
        if (!mediaList.isArray() || queries == null || queries.isEmpty()) {
            return null;
        }
        BangumiService.AniListMedia best = null;
        double bestScore = 0;
        for (JsonNode m : mediaList) {
            List<String> titles = new ArrayList<>();
            JsonNode titleNode = m.path("title");
            for (String f : new String[]{"native", "romaji", "english"}) {
                String v = titleNode.path(f).asText("").trim();
                if (!v.isBlank()) titles.add(v);
            }
            m.path("synonyms").forEach(s -> {
                String v = s.asText("").trim();
                if (!v.isBlank()) titles.add(v);
            });

            double score = 0;
            for (String q : queries) {
                for (String t : titles) {
                    score = Math.max(score, titleMatchScore(q, t));
                }
            }
            if (score < 0.65) {
                continue;
            }
            String banner = m.path("bannerImage").asText("").trim();
            if (!isAllowedMediaImageUrl(banner)) {
                banner = "";
            }
            String cover = m.path("coverImage").path("extraLarge").asText("").trim();
            if (cover.isBlank()) {
                cover = m.path("coverImage").path("large").asText("").trim();
            }
            if (!isAllowedMediaImageUrl(cover)) {
                cover = "";
            }
            if (banner.isBlank() && cover.isBlank()) {
                continue;
            }
            double ranked = score + (banner.isBlank() ? 0.0 : 0.05);
            if (ranked > bestScore) {
                bestScore = ranked;
                best = new BangumiService.AniListMedia(banner.isBlank() ? null : banner, cover.isBlank() ? null : cover);
            }
        }
        return best;
    }

    static LocalDate[] parseSeasonRange(String season) {
        if (season == null) return null;
        var m = SEASON_CODE.matcher(season.trim().toUpperCase(Locale.ROOT));
        if (!m.matches()) return null;
        int year = Integer.parseInt(m.group(1));
        int q = Integer.parseInt(m.group(2));
        int startMonth = (q - 1) * 3 + 1;
        LocalDate start = LocalDate.of(year, startMonth, 1);
        LocalDate end = start.plusMonths(3).minusDays(1);
        return new LocalDate[]{start, end};
    }

    /** 解析 bangumi-data data.json → { bangumiSubjectId: "HH:mm" (Asia/Shanghai) }。 */
    static Map<Long, String> parseBangumiDataAirTimes(JsonNode root) {
        Map<Long, String> out = new HashMap<>();
        JsonNode items = root.path("items");
        if (!items.isArray()) return out;
        for (JsonNode item : items) {
            String begin = item.path("begin").asText("").trim();
            if (begin.isBlank()) continue;
            String hhmm;
            try {
                hhmm = Instant.parse(begin).atZone(SHANGHAI).format(HHMM);
            } catch (Exception ignored) {
                continue;
            }
            JsonNode sites = item.path("sites");
            if (!sites.isArray()) continue;
            for (JsonNode site : sites) {
                if (!"bangumi".equals(site.path("site").asText(""))) continue;
                String rawId = site.path("id").asText("").trim();
                try {
                    long sid = Long.parseLong(rawId);
                    out.put(sid, hhmm);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return out;
    }

    /** 解析 Bangumi v0 /subjects/{id} 响应。 */
    static BangumiService.EnrichedDetail parseV0SubjectDetail(JsonNode detail) {
        String name = detail.path("name").asText("").trim();
        String nameCn = detail.path("name_cn").asText("").trim();
        String summary = detail.path("summary").asText("").trim();
        LocalDate airDate = parseDate(detail.path("date").asText(""));
        Double rating = detail.path("rating").path("score").isNumber()
                ? detail.path("rating").path("score").asDouble() : null;
        if (rating != null && rating <= 0) rating = null;

        LinkedHashSet<String> tags = new LinkedHashSet<>();
        detail.path("meta_tags").forEach(t -> {
            String v = t.asText("").trim();
            if (!v.isBlank()) tags.add(v);
        });
        List<JsonNode> rawTags = new ArrayList<>();
        detail.path("tags").forEach(rawTags::add);
        rawTags.stream()
                .sorted((a, b) -> Integer.compare(b.path("count").asInt(0), a.path("count").asInt(0)))
                .limit(12)
                .forEach(t -> {
                    String v = t.path("name").asText("").trim();
                    if (!v.isBlank()) tags.add(v);
                });

        String mediaType = detail.path("platform").asText("").trim();
        if (mediaType.length() > 24) mediaType = mediaType.substring(0, 24);

        boolean isLikelyChinese = tags.contains("国产") || tags.contains("中国") || tags.contains("国漫");
        boolean isLikelyJapanese = !isLikelyChinese && (JAPANESE_KANA.matcher(name).find() || tags.contains("日本"));

        String studio = extractStudio(detail.path("infobox"));
        String airTime = extractAirTime(detail.path("infobox"), isLikelyJapanese);

        return new BangumiService.EnrichedDetail(
                nameCn, summary, airDate, rating, List.copyOf(tags), airTime, studio, mediaType);
    }

    static String parseTimeFromText(String raw, boolean assumeJst) {
        if (raw == null || raw.isBlank()) return null;
        var m = TIME_PATTERN.matcher(raw);
        if (!m.find()) return null;
        int hour = Integer.parseInt(m.group(1));
        int minute = Integer.parseInt(m.group(2));
        if (minute < 0 || minute > 59 || hour < 0 || hour > 30) return null;

        boolean convertJst;
        if (containsChinaMarker(raw)) {
            convertJst = false;
        } else if (hour >= 24 || containsJapanMarker(raw)) {
            convertJst = true;
        } else {
            convertJst = assumeJst;
        }
        int totalMin = hour * 60 + minute;
        if (convertJst) {
            totalMin -= 60;
        }
        totalMin = ((totalMin % 1440) + 1440) % 1440;
        return String.format(Locale.ROOT, "%02d:%02d", totalMin / 60, totalMin % 60);
    }

    /** 优先大图（Banner 需要），回退 medium/common。 */
    static String pickImage(JsonNode images) {
        for (String field : new String[]{"large", "medium", "common"}) {
            String v = images.path(field).asText("");
            if (!v.isBlank()) return v;
        }
        return "";
    }

    static LocalDate parseDate(String s) {
        try {
            return LocalDate.parse(s.substring(0, 10));
        } catch (Exception e) {
            return null;
        }
    }

    private static String extractStudio(JsonNode infobox) {
        if (!infobox.isArray()) return "";
        String fallback = "";
        for (JsonNode item : infobox) {
            String key = item.path("key").asText("").trim();
            if ("动画制作".equals(key)) {
                String v = formatInfoboxValue(item.path("value"), 2);
                if (!v.isBlank()) return truncate(v, 120);
            } else if (fallback.isBlank() && ("制作".equals(key) || "出品".equals(key))) {
                String v = formatInfoboxValue(item.path("value"), 2);
                if (!v.isBlank()) fallback = truncate(v, 120);
            }
        }
        return fallback;
    }

    private static String extractAirTime(JsonNode infobox, boolean isLikelyJapanese) {
        if (!infobox.isArray()) return null;
        String[] priorityKeys = {"放送时间", "播放时间", "播出时间", "放送星期", "放送开始"};
        for (String targetKey : priorityKeys) {
            for (JsonNode item : infobox) {
                if (!targetKey.equals(item.path("key").asText("").trim())) continue;
                String parsed = parseInfoboxTime(item.path("value"), isLikelyJapanese);
                if (parsed != null) return parsed;
            }
        }
        return null;
    }

    private static String parseInfoboxTime(JsonNode valueNode, boolean isLikelyJapanese) {
        if (valueNode.isString()) {
            return parseTimeFromText(valueNode.asText(""), isLikelyJapanese);
        }
        if (valueNode.isArray()) {
            for (JsonNode entry : valueNode) {
                String k = entry.path("k").asText("");
                String v = entry.path("v").asText("");
                if (containsChinaMarker(k) || containsChinaMarker(v)) {
                    String t = parseTimeFromText(v, false);
                    if (t != null) return t;
                }
            }
            for (JsonNode entry : valueNode) {
                String k = entry.path("k").asText("");
                String v = entry.path("v").asText("");
                boolean jst = containsJapanMarker(k) || containsJapanMarker(v) || isLikelyJapanese;
                String t = parseTimeFromText(v, jst);
                if (t != null) return t;
            }
        }
        return null;
    }

    private static boolean containsChinaMarker(String s) {
        if (s == null || s.isBlank()) return false;
        return s.contains("中国") || s.contains("北京") || s.contains("CST") || s.contains("UTC+8")
                || s.contains("哔哩") || s.contains("B站") || s.contains("腾讯") || s.contains("优酷") || s.contains("爱奇艺");
    }

    private static boolean containsJapanMarker(String s) {
        if (s == null || s.isBlank()) return false;
        return s.contains("日本") || s.contains("JST") || s.contains("UTC+9") || s.contains("TOKYO")
                || s.contains("東京") || s.contains("东京") || s.contains("MX") || s.contains("TBS");
    }

    private static String formatInfoboxValue(JsonNode valueNode, int maxItems) {
        if (valueNode.isString()) return valueNode.asText("").trim();
        if (valueNode.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode entry : valueNode) {
                String v = entry.path("v").asText("").trim();
                if (!v.isBlank()) {
                    parts.add(v);
                    if (parts.size() >= maxItems) break;
                }
            }
            return String.join(" / ", parts);
        }
        return "";
    }

    private static String truncate(String s, int maxLen) {
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
