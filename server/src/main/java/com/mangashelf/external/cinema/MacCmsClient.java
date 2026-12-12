package com.mangashelf.external.cinema;

import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.MangaShelfProperties;
import com.mangashelf.config.ProviderResilienceGuard;
import com.mangashelf.external.provider.FastPlaybackResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * MacCMS V10 JSON 采集接口客户端（影视专区 Phase 1）：
 * - 统一经 {@link ExternalHttpClients} 构造 {@code Redirect.NEVER} 客户端；
 * - 手动最多 2 跳重定向，逐跳执行 {@link CinemaUriValidator} 公网防 SSRF 校验并共享单一总超时预算；
 * - 使用 {@link BoundedBodyHandler} 实现端到端读超时与 2 MiB 响应体硬上限；
 * - 读取响应体与 JSON 结构校验均在 {@link ProviderResilienceGuard} 内执行，确保脏响应与超时正确推进断路器。
 */
@Component
public class MacCmsClient {

    private static final String UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final int MAX_REDIRECTS = 2;
    private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
    private static final Pattern GROUP_SPLIT = Pattern.compile(Pattern.quote("$$$"));
    private static final Pattern HTML_TAG = Pattern.compile("<[^>]+>");

    public record Category(int typeId, String name, int parentId) {
    }

    public record VodSummary(
            String sourceKey,
            String sourceName,
            String vodId,
            String title,
            String cover,
            String remarks,
            String year,
            String area,
            String typeName,
            String updatedAt,
            int episodeCount,
            boolean hasM3u8) {
    }

    public record PlayEpisode(int ordinal, String title, String url, String kind) {
    }

    public record PlayLine(String name, boolean m3u8, List<PlayEpisode> episodes) {
    }

    public record VodDetail(
            String sourceKey,
            String sourceName,
            String vodId,
            String title,
            String subTitle,
            String cover,
            String remarks,
            String year,
            String area,
            String typeName,
            String director,
            String actors,
            String summary,
            String updatedAt,
            List<PlayLine> playLines) {
    }

    public record PageResult(
            String sourceKey,
            String sourceName,
            int page,
            int pageCount,
            int total,
            List<VodSummary> items) {
    }

    public record CheckResult(
            boolean ok,
            int latencyMs,
            int totalCount,
            int categoryCount,
            String error) {
    }

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final CinemaUriValidator uriValidator;
    private final ProviderResilienceGuard resilience;
    private final Duration defaultTimeout;

    @Autowired
    public MacCmsClient(ExternalHttpClients httpClients,
                        MangaShelfProperties props,
                        ObjectMapper objectMapper,
                        CinemaUriValidator uriValidator,
                        ObjectProvider<ProviderResilienceGuard> resilienceProvider) {
        this(httpClients,
                Duration.ofMillis(props.effectiveCinema().effectiveSourceTimeoutMs()),
                objectMapper,
                uriValidator,
                resilienceProvider == null ? null : resilienceProvider.getIfAvailable());
    }

    MacCmsClient(ExternalHttpClients httpClients,
                 Duration defaultTimeout,
                 ObjectMapper objectMapper,
                 CinemaUriValidator uriValidator,
                 ProviderResilienceGuard resilience) {
        this.defaultTimeout = defaultTimeout;
        this.httpClient = httpClients.client(defaultTimeout, HttpClient.Redirect.NEVER);
        this.objectMapper = objectMapper;
        this.uriValidator = uriValidator;
        this.resilience = resilience;
    }

    static String providerKey(String sourceKey) {
        return "cinema:" + sourceKey;
    }

    public CheckResult checkSource(CinemaSource source) {
        long startNanos = System.nanoTime();
        try {
            URI uri = buildApiUri(source.apiUrl(), "ac=list&pg=1");
            JsonNode root = fetchJson(source.sourceKey(), "check", uri, defaultTimeout);
            int total = root.path("total").asInt(0);
            int catCount = root.path("class").isArray() ? root.path("class").size() : 0;
            return new CheckResult(true, elapsedMs(startNanos), total, catCount, "");
        } catch (Exception e) {
            return new CheckResult(false, elapsedMs(startNanos), 0, 0, safeErrorSummary(e));
        }
    }

    public List<Category> fetchCategories(CinemaSource source) throws Exception {
        URI uri = buildApiUri(source.apiUrl(), "ac=list&pg=1");
        JsonNode root = fetchJson(source.sourceKey(), "categories", uri, defaultTimeout);
        List<Category> out = new ArrayList<>();
        JsonNode classes = root.path("class");
        if (classes.isArray()) {
            for (JsonNode c : classes) {
                int id = parseIntFlexible(c.path("type_id"), -1);
                String name = c.path("type_name").asText("").trim();
                int pid = parseIntFlexible(c.path("type_pid"), 0);
                if (id > 0 && !name.isBlank()) {
                    out.add(new Category(id, name, pid));
                }
            }
        }
        return List.copyOf(out);
    }

    public PageResult fetchLatest(CinemaSource source, Integer typeId, int page) throws Exception {
        int safePage = Math.max(1, page);
        StringBuilder q = new StringBuilder("ac=videolist&pg=").append(safePage);
        if (typeId != null && typeId > 0) {
            q.append("&t=").append(typeId);
        }
        URI uri = buildApiUri(source.apiUrl(), q.toString());
        JsonNode root = fetchJson(source.sourceKey(), "latest", uri, defaultTimeout);
        List<VodSummary> items = parseSummaryList(source, root.path("list"));
        int parsedPage = Math.max(1, parseIntFlexible(root.path("page"), safePage));
        int pageCount = Math.max(1, parseIntFlexible(root.path("pagecount"), 1));
        int total = Math.max(items.size(), parseIntFlexible(root.path("total"), items.size()));
        return new PageResult(source.sourceKey(), source.name(), parsedPage, pageCount, total, items);
    }

    public List<VodSummary> search(CinemaSource source, String keyword, Duration timeout) throws Exception {
        String encoded = URLEncoder.encode(keyword.trim(), StandardCharsets.UTF_8);
        URI uri = buildApiUri(source.apiUrl(), "ac=videolist&wd=" + encoded);
        JsonNode root = fetchJson(source.sourceKey(), "search", uri, timeout != null ? timeout : defaultTimeout);
        return parseSummaryList(source, root.path("list"));
    }

    public VodDetail fetchDetail(CinemaSource source, String vodId) throws Exception {
        String encoded = URLEncoder.encode(vodId.trim(), StandardCharsets.UTF_8);
        URI uri = buildApiUri(source.apiUrl(), "ac=detail&ids=" + encoded);
        JsonNode root = fetchJson(source.sourceKey(), "detail", uri, defaultTimeout);
        JsonNode list = root.path("list");
        if (!list.isArray() || list.isEmpty()) {
            return null;
        }
        JsonNode item = list.get(0);
        for (JsonNode cand : list) {
            if (vodId.trim().equals(cand.path("vod_id").asText("").trim())) {
                item = cand;
                break;
            }
        }
        String resolvedId = item.path("vod_id").asText("").trim();
        if (resolvedId.isBlank()) {
            resolvedId = vodId.trim();
        }
        List<PlayLine> lines = parsePlayLines(
                item.path("vod_play_from").asText(""),
                item.path("vod_play_url").asText(""));
        return new VodDetail(
                source.sourceKey(),
                source.name(),
                resolvedId,
                item.path("vod_name").asText("").trim(),
                item.path("vod_sub").asText("").trim(),
                sanitizeHttpUrl(item.path("vod_pic").asText("")),
                item.path("vod_remarks").asText("").trim(),
                item.path("vod_year").asText("").trim(),
                item.path("vod_area").asText("").trim(),
                item.path("type_name").asText("").trim(),
                item.path("vod_director").asText("").trim(),
                item.path("vod_actor").asText("").trim(),
                stripHtml(item.path("vod_content").asText("")),
                item.path("vod_time").asText("").trim(),
                lines);
    }

    private JsonNode fetchJson(String sourceKey, String operation, URI initialUri, Duration timeout) throws Exception {
        String pKey = providerKey(sourceKey);
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        ProviderResilienceGuard.CheckedSupplier<JsonNode> task = () -> {
            byte[] body = fetchBytesFollowingSafeRedirects(initialUri, deadlineNanos);
            return parseAndValidateMacCmsJson(body);
        };
        if (resilience == null) {
            return task.get();
        }
        return resilience.execute(pKey, operation, timeout, task);
    }

    private JsonNode parseAndValidateMacCmsJson(byte[] body) throws IOException {
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (Exception e) {
            throw new IOException("片源响应不是合法 JSON");
        }
        if (root == null || !root.isObject()) {
            throw new IOException("片源响应结构无效");
        }
        JsonNode codeNode = root.get("code");
        if (codeNode != null && !codeNode.isNull()) {
            int code = parseIntFlexible(codeNode, -1);
            if (code != 1) {
                String msg = root.path("msg").asText("").trim();
                throw new IOException("片源返回错误码 " + code + (msg.isBlank() ? "" : ": " + truncate(msg, 80)));
            }
        } else if (!root.has("list") && !root.has("class")) {
            throw new IOException("片源响应缺少 list/class 字段");
        }
        return root;
    }

    private byte[] fetchBytesFollowingSafeRedirects(URI initialUri, long deadlineNanos) throws Exception {
        URI current = initialUri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (!uriValidator.isSafe(current)) {
                throw new IOException("目标地址未通过公网安全校验");
            }
            long remainMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainMs <= 20L) {
                throw new ProviderResilienceGuard.CallerBudgetExceededException("片源请求超出超时预算");
            }
            HttpRequest req = HttpRequest.newBuilder(current)
                    .timeout(Duration.ofMillis(remainMs))
                    .header("User-Agent", UA)
                    .header("Accept", "application/json, text/plain, */*")
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, BoundedBodyHandler.ofMaxBytes(MAX_BODY_BYTES, "2 MiB"));
            int status = resp.statusCode();
            if (isRedirect(status)) {
                if (hop >= MAX_REDIRECTS) {
                    throw new IOException("片源重定向次数超过上限");
                }
                String loc = resp.headers().firstValue("location").orElse("");
                if (loc.isBlank()) {
                    throw new IOException("片源重定向缺少 Location 头");
                }
                URI next;
                try {
                    next = current.resolve(loc.trim());
                } catch (IllegalArgumentException e) {
                    throw new IOException("片源重定向地址无效");
                }
                if (!uriValidator.isSafe(next)) {
                    throw new IOException("重定向目标未通过公网安全校验");
                }
                current = next;
                continue;
            }
            if (status != 200) {
                throw new IOException("片源返回 HTTP " + status);
            }
            return resp.body();
        }
        throw new IOException("片源请求失败");
    }

    private List<VodSummary> parseSummaryList(CinemaSource source, JsonNode list) {
        List<VodSummary> out = new ArrayList<>();
        if (!list.isArray()) {
            return out;
        }
        for (JsonNode v : list) {
            String vodId = v.path("vod_id").asText("").trim();
            String title = v.path("vod_name").asText("").trim();
            if (vodId.isBlank() || title.isBlank()) {
                continue;
            }
            List<PlayLine> lines = parsePlayLines(
                    v.path("vod_play_from").asText(""),
                    v.path("vod_play_url").asText(""));
            int maxEpisodes = 0;
            boolean hasM3u8 = false;
            for (PlayLine line : lines) {
                if (line.episodes().size() > maxEpisodes) {
                    maxEpisodes = line.episodes().size();
                }
                if (line.m3u8()) {
                    hasM3u8 = true;
                }
            }
            out.add(new VodSummary(
                    source.sourceKey(),
                    source.name(),
                    vodId,
                    title,
                    sanitizeHttpUrl(v.path("vod_pic").asText("")),
                    v.path("vod_remarks").asText("").trim(),
                    v.path("vod_year").asText("").trim(),
                    v.path("vod_area").asText("").trim(),
                    v.path("type_name").asText("").trim(),
                    v.path("vod_time").asText("").trim(),
                    maxEpisodes,
                    hasM3u8));
        }
        return out;
    }

    /**
     * 解析 MacCMS V10 的 {@code vod_play_from} 与 {@code vod_play_url}：
     * - 兼容两段式（标题$URL）、三段式（标题$URL$标识）与单 URL 电影条目；
     * - 仅放行 http/https 地址并将协议前缀小写化，准确通过 {@link FastPlaybackResolver#directVideoKind(String)} 判定 hls/mp4/embed；
     * - 仅当线路实际包含直连 hls 剧集时 {@code m3u8 == true}，避免仅靠线路名称误判；
     * - 排序：含直连 hls(m3u8) 的线路优先，其次直连 mp4，最后网页 embed。
     */
    static List<PlayLine> parsePlayLines(String playFrom, String playUrl) {
        if (playUrl == null || playUrl.isBlank()) {
            return List.of();
        }
        String[] fromParts = (playFrom == null || playFrom.isBlank())
                ? new String[0]
                : GROUP_SPLIT.split(playFrom, -1);
        String[] urlGroups = GROUP_SPLIT.split(playUrl, -1);

        List<PlayLine> parsed = new ArrayList<>();
        for (int i = 0; i < urlGroups.length; i++) {
            String rawGroup = urlGroups[i];
            if (rawGroup == null || rawGroup.isBlank()) {
                continue;
            }
            String lineName = (i < fromParts.length && !fromParts[i].isBlank())
                    ? fromParts[i].trim()
                    : "线路" + (i + 1);
            List<PlayEpisode> episodes = new ArrayList<>();
            Set<String> seenUrls = new LinkedHashSet<>();
            int ordinal = 0;
            for (String segment : rawGroup.split("#")) {
                String seg = segment.trim();
                if (seg.isEmpty()) {
                    continue;
                }
                String epTitle;
                String epUrl;
                if (seg.indexOf('$') >= 0) {
                    String[] parts = seg.split("\\$");
                    epTitle = parts.length > 0 ? parts[0].trim() : "";
                    epUrl = parts.length > 1 ? parts[1].trim() : "";
                } else {
                    epTitle = "正片";
                    epUrl = seg;
                }
                String safeUrl = sanitizeHttpUrl(epUrl);
                if (safeUrl.isEmpty() || !seenUrls.add(safeUrl)) {
                    continue;
                }
                ordinal++;
                if (epTitle.isEmpty()) {
                    epTitle = "第" + ordinal + "集";
                }
                String directKind = FastPlaybackResolver.directVideoKind(safeUrl);
                String kind = directKind != null ? directKind : "embed";
                episodes.add(new PlayEpisode(ordinal, epTitle, safeUrl, kind));
            }
            if (episodes.isEmpty()) {
                continue;
            }
            boolean hasHls = episodes.stream().anyMatch(e -> "hls".equals(e.kind()));
            parsed.add(new PlayLine(lineName, hasHls, List.copyOf(episodes)));
        }

        parsed.sort(Comparator.comparingInt(MacCmsClient::lineRank));
        return List.copyOf(parsed);
    }

    private static int lineRank(PlayLine line) {
        if (line.m3u8() && line.name().toLowerCase(Locale.ROOT).contains("m3u8")) return 0;
        if (line.m3u8()) return 1;
        boolean hasMp4 = line.episodes().stream().anyMatch(e -> "mp4".equals(e.kind()));
        if (hasMp4) return 2;
        return 3;
    }

    static URI buildApiUri(String apiUrl, String queryParams) {
        String trimmed = apiUrl.trim();
        String sep = trimmed.contains("?") ? (trimmed.endsWith("?") || trimmed.endsWith("&") ? "" : "&") : "?";
        return URI.create(trimmed + sep + queryParams);
    }

    static String sanitizeHttpUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim();
        int colon = trimmed.indexOf("://");
        if (colon <= 0) {
            return "";
        }
        String scheme = trimmed.substring(0, colon).toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return "";
        }
        String normalized = scheme + trimmed.substring(colon);
        try {
            URI u = URI.create(normalized);
            if (u.getHost() == null || u.getHost().isBlank()) {
                return "";
            }
            return normalized;
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    static String stripHtml(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return HTML_TAG.matcher(raw)
                .replaceAll(" ")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static int parseIntFlexible(JsonNode node, int fallback) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return fallback;
        }
        if (node.isNumber()) {
            return node.asInt(fallback);
        }
        String text = node.asText("").trim();
        if (text.isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int elapsedMs(long startNanos) {
        return (int) Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    static String safeErrorSummary(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        Throwable target = t;
        while (target.getCause() != null && target.getCause() != target
                && (target.getMessage() == null || target.getMessage().isBlank())) {
            target = target.getCause();
        }
        String msg = target.getMessage();
        if (msg == null || msg.isBlank()) {
            return target.getClass().getSimpleName();
        }
        return truncate(msg.replaceAll("[\\r\\n]+", " ").trim(), 180);
    }

    private static String truncate(String s, int maxLen) {
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }
}
