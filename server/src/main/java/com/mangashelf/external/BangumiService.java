package com.mangashelf.external;

import com.mangashelf.config.HotspotCache;
import com.mangashelf.config.MangaShelfProperties;
import com.mangashelf.config.ProviderResilienceGuard;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * Bangumi 元数据源与高清图回填编排服务（M9）：
 * 数据访问下沉至 {@link BangumiRepository}，无状态解析与标题匹配下沉至 {@link BangumiTitleMatcher}，
 * RFC 5545 日历导出下沉至 {@link BangumiCalendarIcs}；本类专注远端拉取、缓存编排与按需单飞回填。
 */
@Service
public class BangumiService {

    private static final Logger log = LoggerFactory.getLogger(BangumiService.class);
    private static final String UA = "linkwind/mangashelf-selfhost (personal self-hosted platform)";
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String ANILIST_GRAPHQL_URL = "https://graphql.anilist.co";
    private static final Duration ON_DEMAND_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration ON_DEMAND_NEGATIVE_TTL = Duration.ofHours(24);
    private static final int MAX_BANNER_BYTES = 5 * 1024 * 1024;
    private static final String[] BANGUMI_DATA_URLS = {
            "https://cdn.jsdelivr.net/npm/bangumi-data@0.3/dist/data.json",
            "https://unpkg.com/bangumi-data@0.3/dist/data.json"
    };
    private static final String ANILIST_SEARCH_QUERY = """
            query ($search: String) {
              Page(page: 1, perPage: 5) {
                media(search: $search, type: ANIME, sort: SEARCH_MATCH) {
                  id
                  title { romaji english native }
                  synonyms
                  bannerImage
                  coverImage { extraLarge large }
                }
              }
            }
            """;

    private final MangaShelfProperties props;
    private final BangumiRepository repo;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final CatalogItemWriter itemWriter;
    private final ExternalCatalogRepository catalogItems;
    private final HotspotCache hotspotCache;
    private final CoverCacheService coverCache;
    private final ProviderResilienceGuard resilience;
    private final ExecutorService warmupExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "bangumi-cover-warmup");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentHashMap<UUID, CompletableFuture<OnDemandEnrichResult>> onDemandInflight =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Instant> onDemandNegative = new ConcurrentHashMap<>();

    @Autowired(required = false)
    private Environment env;

    @Autowired
    public BangumiService(MangaShelfProperties props, BangumiRepository repo, ObjectMapper objectMapper,
                          CatalogItemWriter itemWriter, ExternalCatalogRepository catalogItems,
                          HotspotCache hotspotCache, CoverCacheService coverCache,
                          ObjectProvider<ProviderResilienceGuard> resilienceProvider) {
        this(props, repo, objectMapper, itemWriter, catalogItems, hotspotCache, coverCache,
                resilienceProvider == null ? null : resilienceProvider.getIfAvailable());
    }

    BangumiService(MangaShelfProperties props, BangumiRepository repo, ObjectMapper objectMapper,
                   CatalogItemWriter itemWriter, ExternalCatalogRepository catalogItems,
                   HotspotCache hotspotCache, CoverCacheService coverCache,
                   ProviderResilienceGuard resilience) {
        this.props = props;
        this.repo = repo;
        this.objectMapper = objectMapper;
        this.itemWriter = itemWriter;
        this.catalogItems = catalogItems;
        this.hotspotCache = hotspotCache;
        this.coverCache = coverCache;
        this.resilience = resilience;
        var cfg = props.bangumi();
        var builder = HttpClient.newBuilder().connectTimeout(TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL);
        if (cfg != null && cfg.proxy() != null && !cfg.proxy().isBlank()) {
            var uri = resolveProxyUri(cfg.proxy());
            builder.proxy(ProxySelector.of(new InetSocketAddress(uri.getHost(),
                    uri.getPort() == -1 ? 80 : uri.getPort())));
            log.info("Bangumi HTTP via proxy {}", uri);
        }
        this.httpClient = builder.build();
    }

    /** 兼容既有测试构造器。 */
    BangumiService(MangaShelfProperties props, BangumiRepository repo, ObjectMapper objectMapper,
                   CatalogItemWriter itemWriter, ExternalCatalogRepository catalogItems,
                   HotspotCache hotspotCache) {
        this(props, repo, objectMapper, itemWriter, catalogItems, hotspotCache, null, (ProviderResilienceGuard) null);
    }

    @PreDestroy
    void shutdown() {
        warmupExecutor.shutdownNow();
        httpClient.close();
    }

    /** 容器内若配置了宿主机回环代理（127.0.0.1/localhost），自动改写为 host.docker.internal 防止必挂。 */
    static URI resolveProxyUri(String rawProxy) {
        URI uri = URI.create(rawProxy.trim());
        String host = uri.getHost();
        if (host != null && ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))
                && Files.exists(Path.of("/.dockerenv"))) {
            URI rewritten = URI.create(rawProxy.trim().replaceFirst("(?i)127\\.0\\.0\\.1|localhost",
                    "host.docker.internal"));
            log.warn("Bangumi proxy {} points to loopback inside Docker container; rewriting to {}",
                    uri, rewritten);
            return rewritten;
        }
        return uri;
    }

    // ── 公开 DTO ──

    public record Subject(long subjectId, String name, String nameCn, String coverUrl,
                          Double rating, LocalDate airDate, Integer airWeekday, String summary,
                          List<String> tags) {}

    public record Cover(byte[] bytes, String contentType) {}

    public record MatchStats(int local, int viaSearch) {
        public int total() { return local + viaSearch; }
    }

    public record CalendarEntry(long subjectId, String name, String nameCn, String coverUrl,
                                Double rating, Integer airWeekday, boolean covered,
                                String catalogItemId, String workId, String summary,
                                String remarks, Integer episodeCount, String categoryName,
                                LocalDate airDate, String airTime, String studio, String mediaType,
                                String bannerUrl) {
        public CalendarEntry(long subjectId, String name, String nameCn, String coverUrl,
                             Double rating, Integer airWeekday, boolean covered,
                             String catalogItemId, String workId, String summary,
                             String remarks, Integer episodeCount, String categoryName,
                             LocalDate airDate, String airTime, String studio, String mediaType) {
            this(subjectId, name, nameCn, coverUrl, rating, airWeekday, covered,
                    catalogItemId, workId, summary, remarks, episodeCount, categoryName,
                    airDate, airTime, studio, mediaType, null);
        }
    }

    public record SeasonOption(String code, String label) {}

    public record EnrichStats(int checked, int enriched, int failed) {}

    record EnrichedDetail(String nameCn, String summary, LocalDate airDate, Double rating, List<String> tags,
                          String airTime, String studio, String mediaType) {}

    public record AniListMedia(String bannerImage, String coverExtraLarge) {}

    public record OnDemandEnrichResult(Long bangumiSubjectId, String hdCoverUrl) {}

    public record HdEnrichStats(int bannersChecked, int bannersFilled,
                                int catalogChecked, int catalogLinkedBangumi, int catalogFilledHdCover) {}

    // ── 日历同步与封面预热 ──

    /** 拉取本季日历并 upsert 缓存；返回条数。 */
    public int syncCalendar() throws Exception {
        JsonNode weeks = get("https://api.bgm.tv/calendar");
        int n = 0;
        for (JsonNode week : weeks) {
            int weekday = week.path("weekday").path("id").asInt();
            for (JsonNode it : week.path("items")) {
                List<String> tags = new ArrayList<>();
                it.path("tags").forEach(t -> {
                    String tag = t.path("name").asText("").trim();
                    if (!tag.isBlank()) tags.add(tag);
                });
                repo.upsertSubject(new Subject(
                        it.path("id").asLong(),
                        it.path("name").asText(""),
                        it.path("name_cn").asText(""),
                        BangumiTitleMatcher.pickImage(it.path("images")),
                        it.path("rating").path("score").asDouble(0) == 0 ? null : it.path("rating").path("score").asDouble(),
                        BangumiTitleMatcher.parseDate(it.path("air_date").asText("")),
                        weekday,
                        it.path("summary").asText(""),
                        tags), true);
                n++;
            }
        }
        hotspotCache.invalidatePrefix(HotspotCacheKeys.CALENDAR);
        warmCalendarCoversAsync();
        return n;
    }

    /** 仅 API 角色就绪后后台静默预热本季尚未落盘的封面（Worker 不服务 HTTP 封面，跳过预热）。 */
    @EventListener(ApplicationReadyEvent.class)
    public void onReadyWarmCovers() {
        if (env != null && env.matchesProfiles("worker")) {
            return;
        }
        if (props != null && props.bangumi() != null && props.bangumi().enabled()) {
            warmCalendarCoversAsync();
        }
    }

    public void warmCalendarCoversAsync() {
        if (coverCache == null || repo == null) {
            return;
        }
        warmupExecutor.submit(() -> {
            try {
                List<Long> subjectIds = repo.findCalendarCoverWarmupSubjectIds();
                if (subjectIds.isEmpty()) {
                    return;
                }
                int toWarm = 0;
                Semaphore permits = new Semaphore(4);
                try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                    for (long sid : subjectIds) {
                        if (coverCache.isCached("bangumi", sid + "-large")) {
                            continue;
                        }
                        toWarm++;
                        pool.submit(() -> {
                            try {
                                permits.acquire();
                                try {
                                    fetchCover(sid, "large");
                                } finally {
                                    permits.release();
                                }
                            } catch (Exception ignored) {
                                // 单张预热失败不影响其他封面
                            }
                        });
                    }
                }
                if (toWarm > 0) {
                    log.info("bangumi cover warmup finished ({} subjects checked)", toWarm);
                }
                for (long sid : repo.findCalendarBannerWarmupSubjectIds()) {
                    if (!coverCache.isCached("bangumi-banner", sid + "-banner")) {
                        try {
                            fetchBanner(sid);
                        } catch (Exception ignored) {
                            // 单张横幅预热失败不影响其他条目
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("bangumi cover warmup skipped: {}", e.getMessage());
            }
        });
    }

    /** v0 搜索（type=2 动画）；供后续按需匹配扩展使用。 */
    public List<Subject> searchAnime(String keyword) throws Exception {
        return searchAnimeWithTimeout(keyword, TIMEOUT);
    }

    // ── 封面与横幅代理 ──

    public Cover fetchCover(long subjectId, String size) throws Exception {
        String sz = normalizeCoverSize(size);
        if (coverCache != null) {
            CoverCacheService.CoverData data = coverCache.getOrFetch(
                    "bangumi", subjectId + "-" + sz, () -> fetchCoverRemoteQuietly(subjectId, sz));
            return data == null ? null : new Cover(data.bytes(), data.contentType());
        }
        return fetchCoverRemote(subjectId, sz);
    }

    /** 横幅代理：按 subjectId 取高清宽幅 Banner（仅读库内白名单域名 banner_url，防 SSRF）。 */
    public Cover fetchBanner(long subjectId) throws Exception {
        if (coverCache != null) {
            CoverCacheService.CoverData data = coverCache.getOrFetch(
                    "bangumi-banner", subjectId + "-banner", () -> fetchBannerRemoteQuietly(subjectId));
            return data == null ? null : new Cover(data.bytes(), data.contentType());
        }
        return fetchBannerRemote(subjectId);
    }

    private CoverCacheService.CoverData fetchBannerRemoteQuietly(long subjectId) {
        try {
            Cover c = fetchBannerRemote(subjectId);
            return c == null ? null : new CoverCacheService.CoverData(c.bytes(), c.contentType());
        } catch (Exception e) {
            log.warn("bangumi banner fetch failed for {}: {}", subjectId, e.getMessage());
            return null;
        }
    }

    private Cover fetchBannerRemote(long subjectId) throws Exception {
        String url = repo.findBannerUrl(subjectId).map(String::trim).orElse(null);
        if (url == null) return null;
        if (!BangumiTitleMatcher.isAllowedMediaImageUrl(url) || !CoverCacheService.isSafePublicHttpUri(URI.create(url))) {
            log.warn("rejected non-allowlisted banner url for subject {}", subjectId);
            return null;
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", UA)
                .header("Accept", "image/avif,image/webp,image/*,*/*;q=0.8")
                .GET().build();
        Exception lastErr = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                HttpResponse<byte[]> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() != 200) return null;
                String ct = resp.headers().firstValue("content-type").orElse("image/jpeg")
                        .split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
                byte[] body = resp.body();
                if (!ct.startsWith("image/") || body == null || body.length == 0 || body.length > MAX_BANNER_BYTES) {
                    return null;
                }
                return new Cover(body, ct);
            } catch (IOException e) {
                lastErr = e;
                if (attempt < 2) Thread.sleep(200);
            }
        }
        throw lastErr != null ? lastErr : new IOException("Bangumi banner fetch failed");
    }

    private static String normalizeCoverSize(String size) {
        if (size == null || size.isBlank()) {
            return "large";
        }
        return switch (size) {
            case "large", "common", "medium", "small" -> size;
            default -> "large";
        };
    }

    private CoverCacheService.CoverData fetchCoverRemoteQuietly(long subjectId, String size) {
        try {
            Cover c = fetchCoverRemote(subjectId, size);
            return c == null ? null : new CoverCacheService.CoverData(c.bytes(), c.contentType());
        } catch (Exception e) {
            log.warn("bangumi cover fetch failed for {}-{}: {}", subjectId, size, e.getMessage());
            return null;
        }
    }

    private Cover fetchCoverRemote(long subjectId, String size) throws Exception {
        String url = repo.findCoverUrl(subjectId).orElse(null);
        if (url == null) return null;
        if (url.startsWith("http://lain.bgm.tv")) {
            url = "https://" + url.substring("http://".length());
        }
        String seg = switch (size == null ? "common" : size) {
            case "large" -> "l";
            case "common" -> "c";
            case "small" -> "s";
            default -> "m";
        };
        url = url.replaceFirst("/pic/cover/[lmcs]/", "/pic/cover/" + seg + "/");
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", UA)
                .header("Accept", "image/avif,image/webp,image/*,*/*;q=0.8")
                .GET().build();
        Exception lastErr = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                HttpResponse<byte[]> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() != 200) return null;
                String ct = resp.headers().firstValue("content-type").orElse("image/jpeg");
                return new Cover(resp.body(), ct);
            } catch (IOException e) {
                lastErr = e;
                if (attempt < 2) Thread.sleep(200);
            }
        }
        throw lastErr != null ? lastErr : new IOException("Bangumi cover fetch failed");
    }

    // ── 本地匹配与资源站反查 ──

    public MatchStats matchCalendarToCatalog(ExternalSource source) {
        record Candidate(UUID id, String norm) {}

        List<BangumiRepository.SubjectNameRow> subjects = repo.findCalendarSubjectNames();
        repo.resetCatalogSubjectLinks();

        List<Candidate> candidates = new ArrayList<>();
        for (BangumiRepository.CatalogNameRow row : repo.findAllCatalogNames()) {
            String norm = BangumiTitleMatcher.normalizeTitle(row.name());
            if (norm.length() >= 2) {
                candidates.add(new Candidate(row.id(), norm));
            }
        }

        Set<UUID> used = new HashSet<>();
        List<Object[]> updates = new ArrayList<>();
        for (BangumiRepository.SubjectNameRow s : subjects) {
            Candidate best = null;
            double bestScore = 0;
            for (String raw : List.of(s.nameCn(), s.name())) {
                String norm = BangumiTitleMatcher.normalizeTitle(raw);
                if (norm.length() < 2) continue;
                for (Candidate c : candidates) {
                    if (used.contains(c.id())) continue;
                    double score;
                    if (c.norm().equals(norm)) {
                        score = 1.0;
                    } else if (Math.min(c.norm().length(), norm.length()) >= 4) {
                        score = BangumiTitleMatcher.bigramSimilarity(c.norm(), norm);
                    } else {
                        continue;
                    }
                    if (score > bestScore) {
                        bestScore = score;
                        best = c;
                    }
                    if (bestScore >= 1.0) break;
                }
                if (bestScore >= 1.0) break;
            }
            if (best != null && bestScore >= 0.62) {
                used.add(best.id());
                updates.add(new Object[]{s.id(), best.id()});
            }
        }
        repo.batchLinkCatalogSubjects(updates);

        int viaSearch = 0;
        if (source != null) {
            long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
            Set<Long> linked = new HashSet<>();
            for (Object[] u : updates) linked.add((Long) u[0]);
            for (BangumiRepository.SubjectNameRow s : subjects) {
                if (linked.contains(s.id())) continue;
                if (System.nanoTime() > deadline) {
                    log.info("bangumi reverse search budget exhausted after {} links", viaSearch);
                    break;
                }
                try {
                    if (attachViaSearch(source, s.id(), s.nameCn(), s.name())) viaSearch++;
                } catch (Exception e) {
                    log.warn("bangumi reverse search failed for {}: {}", s.id(), e.getMessage());
                }
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        hotspotCache.invalidatePrefix(HotspotCacheKeys.CALENDAR);
        hotspotCache.invalidatePrefix(HotspotCacheKeys.CATALOG);
        hotspotCache.invalidate(HotspotCacheKeys.ANIME_TOP_GENRES);
        return new MatchStats(updates.size(), viaSearch);
    }

    private boolean attachViaSearch(ExternalSource source, long subjectId, String cn, String name) throws Exception {
        for (String keyword : List.of(cn, name)) {
            if (keyword == null || keyword.isBlank()) continue;
            String url = source.baseUrl() + "/api.php/provide/vod/?ac=videolist&wd="
                    + URLEncoder.encode(keyword, StandardCharsets.UTF_8);
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", UA).GET().build();
            HttpResponse<String> resp = sendGuarded("maccms", "reverse_search", request);
            if (resp.statusCode() != 200) continue;
            JsonNode d = objectMapper.readTree(resp.body());
            if (d.path("code").asInt(0) != 1) continue;
            String normTarget = BangumiTitleMatcher.normalizeTitle(keyword);
            for (JsonNode v : d.path("list")) {
                String normCand = BangumiTitleMatcher.normalizeTitle(v.path("vod_name").asText(""));
                boolean similar = normCand.equals(normTarget)
                        || (Math.min(normCand.length(), normTarget.length()) >= 4
                            && BangumiTitleMatcher.bigramSimilarity(normCand, normTarget) >= 0.5)
                        || (normCand.length() >= 4 && (normCand.contains(normTarget) || normTarget.contains(normCand)));
                if (!similar) continue;
                itemWriter.upsertVod(source.id(), v);
                var id = catalogItems.findIdByVod(source.id(), v.path("vod_id").asLong());
                if (id.isPresent()) {
                    catalogItems.linkSubject(id.get(), subjectId);
                    return true;
                }
            }
        }
        return false;
    }

    // ── 时刻表查询 ──

    public List<CalendarEntry> calendar() {
        return calendar("current");
    }

    public List<CalendarEntry> calendar(String season) {
        String key = (season == null || season.isBlank()) ? "current" : season.trim();
        return hotspotCache.getOrLoad("calendar", HotspotCacheKeys.CALENDAR + ":" + key, Duration.ofSeconds(60),
                () -> repo.findCalendarEntries(key));
    }

    public List<SeasonOption> calendarSeasons() {
        return hotspotCache.getOrLoad("calendar", HotspotCacheKeys.CALENDAR + "_seasons", Duration.ofMinutes(5), () -> {
            List<SeasonOption> options = new ArrayList<>();
            options.add(new SeasonOption("current", "本季新番"));
            List<SeasonOption> quarters = repo.listCalendarQuarters();
            options.addAll(quarters);
            if (quarters.size() > 1) {
                options.add(new SeasonOption("all", "全部季度"));
            }
            return List.copyOf(options);
        });
    }

    // ── v0 元数据与 bangumi-data 放送时刻补齐 ──

    public EnrichStats enrichSubjectsMetadata(int maxSubjects) {
        return enrichSubjectsMetadata(maxSubjects, false);
    }

    public EnrichStats enrichSubjectsMetadata(int maxSubjects, boolean force) {
        int limit = Math.min(Math.max(maxSubjects, 1), 150);
        List<Long> subjectIds = repo.findSubjectIdsToEnrich(limit, force);
        int enriched = 0;
        int failed = 0;
        for (int i = 0; i < subjectIds.size(); i++) {
            long sid = subjectIds.get(i);
            try {
                JsonNode detail = get("https://api.bgm.tv/v0/subjects/" + sid);
                EnrichedDetail parsed = BangumiTitleMatcher.parseV0SubjectDetail(detail);
                repo.updateSubjectEnrichedMetadata(sid, parsed);
                enriched++;
            } catch (Exception e) {
                failed++;
                log.warn("bangumi v0 enrich failed for {}: {}", sid, e.getMessage());
            }
            if (i + 1 < subjectIds.size()) {
                try {
                    Thread.sleep(220);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        int timedUpdated = syncAirTimesFromBangumiDataQuietly();
        if (enriched > 0 || timedUpdated > 0) {
            hotspotCache.invalidatePrefix(HotspotCacheKeys.CALENDAR);
            hotspotCache.invalidatePrefix(HotspotCacheKeys.CATALOG);
            hotspotCache.invalidate(HotspotCacheKeys.ANIME_TOP_GENRES);
        }
        return new EnrichStats(subjectIds.size(), enriched, failed);
    }

    public int syncAirTimesFromBangumiDataQuietly() {
        try {
            return syncAirTimesFromBangumiData();
        } catch (Exception e) {
            log.warn("bangumi-data air_time sync skipped: {}", e.getMessage());
            return 0;
        }
    }

    public int syncAirTimesFromBangumiData() throws Exception {
        List<Long> existingIds = repo.findAllSubjectIds();
        if (existingIds.isEmpty()) return 0;
        Set<Long> idSet = new HashSet<>(existingIds);

        JsonNode root = null;
        Exception lastErr = null;
        for (String url : BANGUMI_DATA_URLS) {
            try {
                root = get(url);
                break;
            } catch (Exception e) {
                lastErr = e;
            }
        }
        if (root == null) {
            throw lastErr != null ? lastErr : new IllegalStateException("bangumi-data fetch failed");
        }

        Map<Long, String> times = BangumiTitleMatcher.parseBangumiDataAirTimes(root);
        List<Object[]> batch = new ArrayList<>();
        for (var entry : times.entrySet()) {
            if (idSet.contains(entry.getKey())) {
                batch.add(new Object[]{entry.getValue(), entry.getKey()});
            }
        }
        if (!batch.isEmpty()) {
            repo.batchUpdateAirTimes(batch);
            hotspotCache.invalidatePrefix(HotspotCacheKeys.CALENDAR);
            log.info("bangumi-data air_time synced for {}/{} subjects", batch.size(), existingIds.size());
        }
        return batch.size();
    }

    // ── 高清横幅与按需高清封面回填 ──

    public OnDemandEnrichResult enrichCatalogItemOnDemand(UUID itemId, String itemName) {
        if (itemId == null || itemName == null || itemName.isBlank()) {
            return null;
        }
        String trimmed = itemName.trim();
        if (trimmed.length() < 2 || trimmed.contains("动态漫")) {
            return null;
        }
        Instant negUntil = onDemandNegative.get(itemId);
        if (negUntil != null) {
            if (Instant.now().isBefore(negUntil)) {
                return null;
            }
            onDemandNegative.remove(itemId, negUntil);
        }

        CompletableFuture<OnDemandEnrichResult> created = new CompletableFuture<>();
        CompletableFuture<OnDemandEnrichResult> existing = onDemandInflight.putIfAbsent(itemId, created);
        if (existing != null) {
            return existing.join();
        }
        try {
            OnDemandEnrichResult result = performOnDemandEnrich(itemId, trimmed);
            if (result == null) {
                markOnDemandNegative(itemId);
            }
            created.complete(result);
            return result;
        } catch (Exception e) {
            log.debug("on-demand HD enrich failed for {} ({}): {}", itemId, trimmed, e.getMessage());
            markOnDemandNegative(itemId);
            created.complete(null);
            return null;
        } finally {
            onDemandInflight.remove(itemId, created);
        }
    }

    private OnDemandEnrichResult performOnDemandEnrich(UUID itemId, String itemName) {
        try {
            List<Subject> candidates = searchAnimeWithTimeout(itemName, ON_DEMAND_TIMEOUT);
            Subject best = BangumiTitleMatcher.pickBestBangumiSubject(itemName, candidates);
            if (best != null && best.subjectId() > 0 && best.coverUrl() != null && !best.coverUrl().isBlank()) {
                Subject toSave = best;
                EnrichedDetail v0 = null;
                try {
                    JsonNode detail = getWithTimeout("https://api.bgm.tv/v0/subjects/" + best.subjectId(), ON_DEMAND_TIMEOUT);
                    v0 = BangumiTitleMatcher.parseV0SubjectDetail(detail);
                    String detailCover = BangumiTitleMatcher.pickImage(detail.path("images"));
                    toSave = new Subject(
                            best.subjectId(),
                            detail.path("name").asText(best.name()),
                            v0.nameCn().isBlank() ? best.nameCn() : v0.nameCn(),
                            detailCover.isBlank() ? best.coverUrl() : detailCover,
                            v0.rating(),
                            v0.airDate() != null ? v0.airDate() : best.airDate(),
                            null,
                            v0.summary(),
                            v0.tags().isEmpty() ? best.tags() : v0.tags());
                } catch (Exception ignored) {
                    // v0 详情偶发超时时先保存搜索命中的基础字段与封面
                }
                repo.upsertSubject(toSave, false);
                if (v0 != null) {
                    repo.updateSubjectBroadcastMeta(best.subjectId(), v0);
                }
                catalogItems.linkSubject(itemId, best.subjectId());
                hotspotCache.invalidatePrefix(HotspotCacheKeys.CATALOG);
                hotspotCache.invalidate(HotspotCacheKeys.ANIME_TOP_GENRES);
                return new OnDemandEnrichResult(best.subjectId(), null);
            }
        } catch (Exception e) {
            log.debug("bangumi on-demand search skipped for {}: {}", itemName, e.getMessage());
        }

        try {
            AniListMedia media = queryAniListMedia(ON_DEMAND_TIMEOUT, itemName);
            if (media != null && media.coverExtraLarge() != null && !media.coverExtraLarge().isBlank()) {
                repo.updateCatalogHdCoverUrl(itemId, media.coverExtraLarge());
                if (coverCache != null) {
                    coverCache.evict("catalog", itemId.toString());
                }
                hotspotCache.invalidatePrefix(HotspotCacheKeys.CATALOG);
                return new OnDemandEnrichResult(null, media.coverExtraLarge());
            }
        } catch (Exception e) {
            log.debug("anilist on-demand cover skipped for {}: {}", itemName, e.getMessage());
        }
        return null;
    }

    public HdEnrichStats batchEnrichHdAssets(int bannerLimit, int catalogLimit) {
        int safeBannerLimit = Math.min(Math.max(bannerLimit, 0), 150);
        int safeCatalogLimit = Math.min(Math.max(catalogLimit, 0), 150);

        int bannersChecked = 0;
        int bannersFilled = 0;
        if (safeBannerLimit > 0) {
            List<BangumiRepository.SubjectNameRow> subjects = repo.findSubjectsMissingBanner(safeBannerLimit);
            for (int i = 0; i < subjects.size(); i++) {
                BangumiRepository.SubjectNameRow s = subjects.get(i);
                bannersChecked++;
                try {
                    AniListMedia media = queryAniListMedia(Duration.ofSeconds(8), s.name(), s.nameCn());
                    if (media != null && media.bannerImage() != null && !media.bannerImage().isBlank()) {
                        repo.updateSubjectBannerUrl(s.id(), media.bannerImage());
                        bannersFilled++;
                        try {
                            fetchBanner(s.id());
                        } catch (Exception ignored) {
                            // 预热失败不影响入库，前台访问时会按需再拉
                        }
                    }
                } catch (Exception e) {
                    log.debug("anilist banner batch failed for {}: {}", s.id(), e.getMessage());
                }
                if (i + 1 < subjects.size()) {
                    try {
                        Thread.sleep(380);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        int catalogChecked = 0;
        int catalogLinkedBangumi = 0;
        int catalogFilledHdCover = 0;
        if (safeCatalogLimit > 0) {
            List<BangumiRepository.CatalogNameRow> items = repo.findCatalogItemsForHdEnrich(safeCatalogLimit);
            for (int i = 0; i < items.size(); i++) {
                BangumiRepository.CatalogNameRow c = items.get(i);
                catalogChecked++;
                OnDemandEnrichResult res = enrichCatalogItemOnDemand(c.id(), c.name());
                if (res != null) {
                    if (res.bangumiSubjectId() != null) {
                        catalogLinkedBangumi++;
                    } else if (res.hdCoverUrl() != null) {
                        catalogFilledHdCover++;
                    }
                }
                if (i + 1 < items.size()) {
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        if (bannersFilled > 0 || catalogLinkedBangumi > 0 || catalogFilledHdCover > 0) {
            hotspotCache.invalidatePrefix(HotspotCacheKeys.CALENDAR);
            hotspotCache.invalidatePrefix(HotspotCacheKeys.CATALOG);
            hotspotCache.invalidate(HotspotCacheKeys.ANIME_TOP_GENRES);
        }
        return new HdEnrichStats(bannersChecked, bannersFilled, catalogChecked,
                catalogLinkedBangumi, catalogFilledHdCover);
    }

    AniListMedia queryAniListMedia(Duration timeout, String... rawKeywords) throws Exception {
        List<String> queries = new ArrayList<>();
        for (String kw : rawKeywords) {
            if (kw != null && !kw.isBlank()) {
                String t = kw.trim();
                if (!queries.contains(t)) {
                    queries.add(t);
                }
            }
        }
        if (queries.isEmpty()) {
            return null;
        }
        AniListMedia fallbackCoverOnly = null;
        for (String kw : queries) {
            var payload = objectMapper.createObjectNode();
            payload.put("query", ANILIST_SEARCH_QUERY);
            payload.set("variables", objectMapper.createObjectNode().put("search", kw));
            HttpRequest req = HttpRequest.newBuilder(URI.create(ANILIST_GRAPHQL_URL))
                    .timeout(timeout)
                    .header("User-Agent", UA)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                    .build();
            HttpResponse<String> resp = sendGuarded("anilist", "graphql", req);
            if (resp.statusCode() == 429) {
                log.warn("AniList rate limited (429), backing off 4s");
                Thread.sleep(4000);
                continue;
            }
            if (resp.statusCode() != 200) {
                continue;
            }
            AniListMedia hit = BangumiTitleMatcher.parseBestAniListMatch(objectMapper.readTree(resp.body()), queries);
            if (hit != null) {
                if (hit.bannerImage() != null && !hit.bannerImage().isBlank()) {
                    return hit;
                }
                if (fallbackCoverOnly == null && hit.coverExtraLarge() != null && !hit.coverExtraLarge().isBlank()) {
                    fallbackCoverOnly = hit;
                }
            }
        }
        return fallbackCoverOnly;
    }

    // ── 静态兼容转发（保持同包服务与既有单测零破坏） ──

    public static String buildCalendarIcs(List<CalendarEntry> entries, String calendarName) {
        return BangumiCalendarIcs.buildCalendarIcs(entries, calendarName);
    }

    static boolean isAllowedMediaImageUrl(String rawUrl) {
        return BangumiTitleMatcher.isAllowedMediaImageUrl(rawUrl);
    }

    static String normalizeTitle(String s) {
        return BangumiTitleMatcher.normalizeTitle(s);
    }

    static double bigramSimilarity(String a, String b) {
        return BangumiTitleMatcher.bigramSimilarity(a, b);
    }

    static LocalDate[] parseSeasonRange(String season) {
        return BangumiTitleMatcher.parseSeasonRange(season);
    }

    static Map<Long, String> parseBangumiDataAirTimes(JsonNode root) {
        return BangumiTitleMatcher.parseBangumiDataAirTimes(root);
    }

    static EnrichedDetail parseV0SubjectDetail(JsonNode detail) {
        return BangumiTitleMatcher.parseV0SubjectDetail(detail);
    }

    static String parseTimeFromText(String raw, boolean assumeJst) {
        return BangumiTitleMatcher.parseTimeFromText(raw, assumeJst);
    }

    static Subject pickBestBangumiSubject(String query, List<Subject> candidates) {
        return BangumiTitleMatcher.pickBestBangumiSubject(query, candidates);
    }

    static AniListMedia parseBestAniListMatch(JsonNode root, List<String> queries) {
        return BangumiTitleMatcher.parseBestAniListMatch(root, queries);
    }

    static double titleMatchScore(String a, String b) {
        return BangumiTitleMatcher.titleMatchScore(a, b);
    }

    static int extractSeasonNumber(String title) {
        return BangumiTitleMatcher.extractSeasonNumber(title);
    }

    // ── 内部 HTTP 与负缓存 ──

    private List<Subject> searchAnimeWithTimeout(String keyword, Duration timeout) throws Exception {
        var body = objectMapper.createObjectNode();
        body.put("keyword", keyword);
        body.set("filter", objectMapper.createObjectNode().set("type", objectMapper.createArrayNode().add(2)));
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.bgm.tv/v0/search/subjects?limit=5"))
                .timeout(timeout)
                .header("User-Agent", UA)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        HttpResponse<String> resp = sendGuarded("bangumi", "search", request);
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("Bangumi 搜索 HTTP " + resp.statusCode());
        }
        List<Subject> out = new ArrayList<>();
        for (JsonNode x : objectMapper.readTree(resp.body()).path("data")) {
            List<String> tags = new ArrayList<>();
            x.path("tags").forEach(t -> {
                String tag = t.path("name").asText("").trim();
                if (!tag.isBlank()) tags.add(tag);
            });
            out.add(new Subject(x.path("id").asLong(), x.path("name").asText(""),
                    x.path("name_cn").asText(""), BangumiTitleMatcher.pickImage(x.path("images")), null,
                    BangumiTitleMatcher.parseDate(x.path("date").asText("")), null, "", tags));
        }
        return out;
    }

    private JsonNode getWithTimeout(String url, Duration timeout) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("User-Agent", UA)
                .header("Accept", "application/json")
                .GET().build();
        HttpResponse<String> resp = sendGuarded("bangumi", "get", req);
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("Bangumi HTTP " + resp.statusCode());
        }
        return objectMapper.readTree(resp.body());
    }

    private HttpRequest.Builder requestBuilder(String url) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT)
                .header("User-Agent", UA).header("Accept", "application/json");
    }

    /** GET + 一次重试：代理链路偶发连接超时（实测），重试显著提高同步成功率。 */
    private JsonNode get(String url) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                HttpResponse<String> resp = sendGuarded("bangumi", "get", requestBuilder(url).GET().build());
                if (resp.statusCode() != 200) {
                    throw new IllegalStateException("Bangumi HTTP " + resp.statusCode());
                }
                return objectMapper.readTree(resp.body());
            } catch (IOException e) {
                last = e;
                log.warn("bangumi request attempt {} failed: {}", attempt, e.getMessage());
                Thread.sleep(1000);
            }
        }
        throw last != null ? last : new IllegalStateException("Bangumi request failed");
    }

    private HttpResponse<String> sendGuarded(String provider, String operation, HttpRequest req) throws Exception {
        if (resilience == null) {
            return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        }
        return resilience.execute(provider, operation, () -> httpClient.send(req, HttpResponse.BodyHandlers.ofString()));
    }

    private void markOnDemandNegative(UUID itemId) {
        if (onDemandNegative.size() > 4096) {
            Instant now = Instant.now();
            onDemandNegative.entrySet().removeIf(e -> !now.isBefore(e.getValue()));
            if (onDemandNegative.size() > 4096) {
                onDemandNegative.clear();
            }
        }
        onDemandNegative.put(itemId, Instant.now().plus(ON_DEMAND_NEGATIVE_TTL));
    }
}
