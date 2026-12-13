package com.mangashelf.external.anime;

import com.mangashelf.catalog.CatalogService;
import com.mangashelf.config.ApiException;
import com.mangashelf.config.HotspotCache;
import com.mangashelf.external.provider.HotspotCacheKeys;
import com.mangashelf.external.provider.RuleEngine;
import com.mangashelf.external.provider.TagNormalizer;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.ingestion.DomainEventMessage;
import com.mangashelf.ingestion.DomainEventPublisher;
import com.mangashelf.ingestion.Job;
import com.mangashelf.ingestion.JobCreationService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 资源目录业务（M8 D3/D4）：同步触发、目录浏览、点播物化。 */
@Service
public class ExternalCatalogService {

    private static final long SYNC_DEDUP_WINDOW_SECONDS = 30;

    private final ExternalCatalogRepository catalogItems;
    private final ExternalRepository externals;
    private final CatalogService catalogService;
    private final JobCreationService jobCreation;
    private final DomainEventPublisher domainEvents;
    private final TransactionTemplate tx;
    private final ObjectMapper objectMapper;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final HotspotCache hotspotCache;
    private final BangumiService bangumi;
    private final RuleEngine ruleEngine;
    private final java.util.Map<UUID, java.util.ArrayDeque<Long>> extraLineRateWindows = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<UUID, Long> extraLineItemCooldown = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<UUID, AutoRefreshStamp> autoRefreshStamps = new java.util.concurrent.ConcurrentHashMap<>();

    private record AutoRefreshStamp(int primaryEpisodeCount, long attemptedAtMs) {}

    @org.springframework.beans.factory.annotation.Autowired
    public ExternalCatalogService(ExternalCatalogRepository catalogItems, ExternalRepository externals,
                                  CatalogService catalogService, JobCreationService jobCreation,
                                  DomainEventPublisher domainEvents,
                                  TransactionTemplate tx, ObjectMapper objectMapper,
                                  org.springframework.jdbc.core.JdbcTemplate jdbc,
                                  HotspotCache hotspotCache,
                                  BangumiService bangumi,
                                  RuleEngine ruleEngine) {
        this.catalogItems = catalogItems;
        this.externals = externals;
        this.catalogService = catalogService;
        this.jobCreation = jobCreation;
        this.domainEvents = domainEvents;
        this.tx = tx;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
        this.hotspotCache = hotspotCache;
        this.bangumi = bangumi;
        this.ruleEngine = ruleEngine;
    }

    ExternalCatalogService(ExternalCatalogRepository catalogItems, ExternalRepository externals,
                           CatalogService catalogService, JobCreationService jobCreation,
                           TransactionTemplate tx, ObjectMapper objectMapper,
                           org.springframework.jdbc.core.JdbcTemplate jdbc,
                           HotspotCache hotspotCache) {
        this(catalogItems, externals, catalogService, jobCreation, null, tx, objectMapper, jdbc, hotspotCache, null, null);
    }

    // ── 同步 ──

    public record SyncStarted(UUID jobId) {}

    public SyncStarted triggerSync(CurrentUser user, UUID sourceId, List<Integer> categories, String mode,
                                   Integer hours) {
        requireAdmin(user);
        if (externals.findSource(sourceId).isEmpty()) {
            throw new ApiException(404, "SOURCE_NOT_FOUND", "资源源不存在。");
        }
        var latest = catalogItems.findLatestSyncJob(sourceId);
        boolean active = latest.isPresent()
                && (Job.STATUS_QUEUED.equals(latest.get().status()) || Job.STATUS_RUNNING.equals(latest.get().status()));
        if (!active) {
            String effectiveMode = mode == null ? "full" : mode;
            int effectiveHours = hours == null ? 168 : Math.min(720, Math.max(1, hours));
            String params;
            try {
                var node = objectMapper.createObjectNode();
                node.put("mode", effectiveMode);
                if ("incremental".equals(effectiveMode)) {
                    node.put("hours", effectiveHours);
                }
                node.set("categories", objectMapper.valueToTree(categories == null ? List.of() : categories));
                params = node.toString();
            } catch (Exception e) {
                throw new IllegalStateException("params 序列化失败", e);
            }
            long window = Instant.now().getEpochSecond() / SYNC_DEDUP_WINDOW_SECONDS;
            UUID jobId = jobCreation.create(Job.KIND_CATALOG_SYNC, user.id(), null, null, null, null, null,
                    sourceId, params, "catalog.sync:" + sourceId + ":" + effectiveMode + ":" + effectiveHours + ":" + window);
            return new SyncStarted(jobId);
        }
        return new SyncStarted(latest.map(Job::id).orElse(null));
    }

    public Job syncStatus(CurrentUser user, UUID sourceId) {
        requireAdmin(user);
        return catalogItems.findLatestSyncJob(sourceId).orElse(null);
    }

    // ── Bangumi 元数据同步（M9）──

    public Job triggerBangumiSync(CurrentUser user) {
        requireAdmin(user);
        var latest = catalogItems.findLatestBangumiSyncJob();
        boolean active = latest.isPresent()
                && (Job.STATUS_QUEUED.equals(latest.get().status()) || Job.STATUS_RUNNING.equals(latest.get().status()));
        if (!active) {
            long window = Instant.now().getEpochSecond() / SYNC_DEDUP_WINDOW_SECONDS;
            jobCreation.create(Job.KIND_BANGUMI_SYNC, user.id(), null, null, null, null, null,
                    null, null, "bangumi.sync:" + window);
        }
        return catalogItems.findLatestBangumiSyncJob().orElse(null);
    }

    public Job bangumiSyncStatus(CurrentUser user) {
        requireAdmin(user);
        return catalogItems.findLatestBangumiSyncJob().orElse(null);
    }

    // ── 目录浏览 ──

    public record CatalogItemPage(List<ExternalCatalogItem> items, String nextCursor, long total,
                                  int page, int limit, int totalPages) {}

    public CatalogItemPage listItems(String cursor, int limit, String q, UUID sourceId,
                                     Integer categoryId, String status, String sort, String genre,
                                     Boolean season, Integer page) {
        return listItems(cursor, limit, q, sourceId, categoryId, status, sort, genre, season, null, null, page);
    }

    public CatalogItemPage listItems(String cursor, int limit, String q, UUID sourceId,
                                     Integer categoryId, String status, String sort, String genre,
                                     Boolean season, String year, Integer page) {
        return listItems(cursor, limit, q, sourceId, categoryId, status, sort, genre, season, year, null, page);
    }

    public CatalogItemPage listItems(String cursor, int limit, String q, UUID sourceId,
                                     Integer categoryId, String status, String sort, String genre,
                                     Boolean season, String year, String region, Integer page) {
        int effectiveLimit = Math.min(Math.max(limit, 1), 60);
        boolean hasQuery = q != null && !q.isBlank();
        String effectiveSort = (sort == null || sort.isBlank()) ? "recommended" : sort.trim().toLowerCase();
        boolean useLegacyCursor = cursor != null && !cursor.isBlank() && page == null && "updated".equals(effectiveSort);
        String countKey = HotspotCacheKeys.CATALOG + "count:" + sourceId + ":" + categoryId + ":" + region + ":" + status + ":"
                + genre + ":" + season + ":" + year + ":" + (hasQuery ? q.trim() : "");

        int currentPage = Math.max(page == null ? 1 : page, 1);
        if (!hasQuery && !useLegacyCursor && currentPage == 1) {
            String pageKey = HotspotCacheKeys.CATALOG + "page:public-work:" + effectiveSort + ":" + effectiveLimit + ":" + sourceId + ":"
                    + categoryId + ":" + region + ":" + status + ":" + genre + ":" + season + ":" + year;
            return hotspotCache.getOrLoad("catalog_page", pageKey, Duration.ofSeconds(30), () -> {
                List<ExternalCatalogItem> items = rewriteCovers(catalogItems.page(sourceId, categoryId, null, status,
                        effectiveSort, genre, season, year, region, null, null, 0, effectiveLimit));
                long total = hotspotCache.getOrLoad("catalog_count", countKey, Duration.ofSeconds(60),
                        () -> catalogItems.count(sourceId, categoryId, null, status, genre, season, year, region));
                int totalPages = total == 0 ? 1 : (int) ((total + effectiveLimit - 1) / effectiveLimit);
                String next = 1 < totalPages ? "page:2" : null;
                return new CatalogItemPage(List.copyOf(items), next, total, 1, effectiveLimit, totalPages);
            });
        }

        long total = hasQuery
                ? catalogItems.count(sourceId, categoryId, q, status, genre, season, year, region)
                : hotspotCache.getOrLoad("catalog_count", countKey, Duration.ofSeconds(60),
                        () -> catalogItems.count(sourceId, categoryId, null, status, genre, season, year, region));
        int totalPages = total == 0 ? 1 : (int) ((total + effectiveLimit - 1) / effectiveLimit);

        if (!useLegacyCursor) {
            int offset = (currentPage - 1) * effectiveLimit;
            List<ExternalCatalogItem> items = rewriteCovers(catalogItems.page(sourceId, categoryId, q, status,
                    effectiveSort, genre, season, year, region, null, null, offset, effectiveLimit));
            String next = currentPage < totalPages ? "page:" + (currentPage + 1) : null;
            return new CatalogItemPage(items, next, total, currentPage, effectiveLimit, totalPages);
        }

        Cursor c = decodeCursor(cursor);
        List<ExternalCatalogItem> items = rewriteCovers(catalogItems.page(sourceId, categoryId, q, status,
                effectiveSort, genre, season, year, region, c.updatedAt, c.id, null, effectiveLimit));
        String next = items.size() == effectiveLimit
                ? encodeCursor(coalesce(items.getLast().resourceUpdatedAt(), items.getLast().syncedAt()),
                        items.getLast().id())
                : null;
        return new CatalogItemPage(items, next, total, 1, effectiveLimit, totalPages);
    }

    public List<ExternalCatalogRepository.GenreStat> listGenres() {
        return hotspotCache.getOrLoad("catalog_genres", HotspotCacheKeys.ANIME_TOP_GENRES, Duration.ofMinutes(5),
                () -> catalogItems.topGenres(24));
    }

    /** 查询用户在追的收藏番剧目录 ID 集合（供 .ics 个人追番日历过滤）。 */
    public java.util.Set<String> listFavoriteCatalogIds(UUID userId) {
        return new java.util.HashSet<>(jdbc.query(
                "SELECT catalog_item_id::text FROM favorites WHERE user_id = ? AND catalog_item_id IS NOT NULL AND status = 'WATCHING'",
                (rs, i) -> rs.getString(1), userId));
    }

    private static List<ExternalCatalogItem> rewriteCovers(List<ExternalCatalogItem> items) {
        return items.stream().map(ExternalCatalogService::rewriteCover).toList();
    }

    private static ExternalCatalogItem rewriteCover(ExternalCatalogItem item) {
        if (item == null) {
            return null;
        }
        if (item.bangumiSubjectId() != null) {
            return item.withCoverUrl("/api/v1/bangumi-covers/" + item.bangumiSubjectId() + "?size=large");
        }
        if (item.coverUrl() == null || item.coverUrl().isBlank()) {
            return item;
        }
        if (item.coverUrl().startsWith("http://") || item.coverUrl().startsWith("https://")) {
            return item.withCoverUrl("/api/v1/catalog-covers/" + item.id());
        }
        return item;
    }

    // ── 目录条目详情（M11）──

    public record LineInfo(String name, int episodeCount) {}

    public record CatalogDetail(ExternalCatalogItem item, String bangumiName, String bangumiNameCn,
                                Double rating, String summary, Integer airWeekday,
                                java.time.LocalDate airDate, String airTime, String studio, String mediaType,
                                List<String> tags, List<LineInfo> lines) {}

    public CatalogDetail itemDetail(CurrentUser user, UUID itemId) {
        ExternalCatalogItem item = catalogItems.findItem(itemId).orElseThrow(
                () -> new ApiException(404, "ITEM_NOT_FOUND", "目录条目不存在。"));
        String hdCoverUrl = "";
        if (item.bangumiSubjectId() == null) {
            List<String> hdRows = jdbc.query(
                    "SELECT hd_cover_url FROM external_catalog_items WHERE id = ?",
                    (rs, i) -> rs.getString("hd_cover_url"), itemId);
            hdCoverUrl = hdRows.isEmpty() || hdRows.get(0) == null ? "" : hdRows.get(0);
            if (hdCoverUrl.isBlank() && bangumi != null) {
                try {
                    BangumiService.OnDemandEnrichResult enriched =
                            bangumi.enrichCatalogItemOnDemand(item.id(), item.name());
                    if (enriched != null) {
                        if (enriched.bangumiSubjectId() != null) {
                            item = catalogItems.findItem(itemId).orElse(item);
                        } else if (enriched.hdCoverUrl() != null) {
                            hdCoverUrl = enriched.hdCoverUrl();
                        }
                    }
                } catch (Exception ignored) {
                    // 按需高清封面补齐失败不影响详情页返回
                }
            }
        }
        // Bangumi 元数据（若已桥接），简介可回退到目录来源。
        record B(String orig, String cn, Double rating, String summary, Integer weekday,
                 java.time.LocalDate airDate, String airTime, String studio, String mediaType, List<String> tags) {}
        List<B> rows = jdbc.query(
                """
                SELECT b.name, b.name_cn, b.rating,
                       COALESCE(NULLIF(btrim(b.summary), ''), NULLIF(e.source_summary, '')) AS summary,
                       b.air_weekday, b.air_date, b.air_time, b.studio, b.media_type, b.tags
                  FROM external_catalog_items e
                  LEFT JOIN bangumi_subjects b ON b.subject_id = e.bangumi_subject_id
                 WHERE e.id = ?
                """,
                (rs, i) -> {
                    var r = rs.getBigDecimal("rating");
                    var d = rs.getDate("air_date");
                    var arr = rs.getArray("tags");
                    List<String> tagList = arr == null ? List.of() : List.of((String[]) arr.getArray());
                    return new B(rs.getString("name"), rs.getString("name_cn"),
                            r == null ? null : r.doubleValue(), rs.getString("summary"),
                            (Integer) rs.getObject("air_weekday"),
                            d == null ? null : d.toLocalDate(),
                            rs.getString("air_time"),
                            rs.getString("studio"),
                            rs.getString("media_type"),
                            tagList);
                }, itemId);
        B b = rows.isEmpty() ? null : rows.get(0);
        List<LineInfo> lines = new ArrayList<>();
        try {
            for (var g : objectMapper.readTree(item.playGroups())) {
                int count = 0;
                for (String seg : g.path("raw").asText().split("#")) {
                    if (seg.contains("$")) count++;
                }
                if (count > 0) lines.add(new LineInfo(g.path("from").asText("线路"), count));
            }
        } catch (Exception ignored) {
            // 线路解析失败只影响详情展示
        }
        List<String> mergedTags = new ArrayList<>();
        if (b != null && b.tags() != null) {
            mergedTags.addAll(b.tags());
        }
        mergedTags.addAll(catalogItems.findTags(itemId));
        ExternalCatalogItem displayItem = rewriteCover(item);
        if (displayItem.bangumiSubjectId() == null && !hdCoverUrl.isBlank()) {
            displayItem = displayItem.withCoverUrl("/api/v1/catalog-covers/" + displayItem.id() + "?v=hd");
        }
        return new CatalogDetail(displayItem,
                b == null ? null : b.orig(),
                b == null ? null : b.cn(),
                (b != null && b.rating() != null) ? b.rating() : item.rating(),
                b == null ? null : b.summary(),
                b == null ? null : b.weekday(),
                b == null ? null : b.airDate(),
                b == null ? null : b.airTime(),
                b == null ? null : b.studio(),
                b == null ? null : b.mediaType(),
                TagNormalizer.normalize(mergedTags),
                lines);
    }

    // ── 浏览态播放（M20）：剧集挂目录条目，不建作品 ──

    public record BrowseEpisode(UUID id, String title, int ordinal, String lineName,
                                int lineRank, String episodeType) {}

    public record BrowseLine(String name, int rank, List<BrowseEpisode> episodes) {}

    public record BrowseEpisodes(ExternalCatalogItem item, List<BrowseLine> lines, UUID selectedEpisodeId) {}

    /** 返回目录条目的剧集（首次按线路懒生成，不创建作品）。 */
    public BrowseEpisodes browseEpisodes(CurrentUser user, UUID itemId) {
        return browseEpisodes(user, itemId, null);
    }

    public BrowseEpisodes browseEpisodes(CurrentUser user, UUID itemId, UUID episodeId) {
        ExternalCatalogItem item = catalogItems.findItem(itemId).orElseThrow(
                () -> new ApiException(404, "ITEM_NOT_FOUND", "目录条目不存在。"));
        ensureBrowseEpisodes(item);
        var eps = externals.listEpisodesByCatalogItem(itemId);
        UUID selected = episodeId == null ? null : selectBrowseEpisode(item, eps, episodeId);
        var byLine = new java.util.LinkedHashMap<String, BrowseLine>();
        for (var e : eps) {
            byLine.computeIfAbsent(e.lineName(), k -> new BrowseLine(k, e.lineRank(), new ArrayList<>()))
                    .episodes().add(new BrowseEpisode(e.id(), e.title(), e.ordinal(),
                            e.lineName(), e.lineRank(), e.episodeType()));
        }
        var lines = byLine.values().stream()
                .sorted(java.util.Comparator.comparingInt(BrowseLine::rank))
                .toList();
        return new BrowseEpisodes(rewriteCover(item), lines, selected);
    }

    private UUID selectBrowseEpisode(ExternalCatalogItem item, List<ExternalEpisode> episodes, UUID requestedId) {
        if (episodes.stream().anyMatch(e -> e.id().equals(requestedId))) {
            return requestedId;
        }
        return externals.findEpisode(requestedId)
                .filter(e -> e.workId() != null && e.workId().equals(item.workId()))
                .flatMap(old -> episodes.stream().filter(e -> e.sourceId().equals(old.sourceId())
                        && e.lineName().equals(old.lineName()) && e.ordinal() == old.ordinal()).findFirst())
                .map(ExternalEpisode::id)
                .orElseThrow(() -> new ApiException(404, "EPISODE_NOT_FOUND", "当前目录没有对应剧集。"));
    }

    /** 浏览态播放目标：首选线路的第一集（按 rank、ordinal）。 */
    public UUID browsePlayTarget(CurrentUser user, UUID itemId) {
        ExternalCatalogItem item = catalogItems.findItem(itemId).orElseThrow(
                () -> new ApiException(404, "ITEM_NOT_FOUND", "目录条目不存在。"));
        ensureBrowseEpisodes(item);
        return externals.listEpisodesByCatalogItem(itemId).stream()
                .min(java.util.Comparator.comparingInt(ExternalEpisode::lineRank)
                        .thenComparingInt(ExternalEpisode::ordinal))
                .map(ExternalEpisode::id).orElse(null);
    }

    /** 懒生成与追更：目录条目尚无主源剧集或资源站已更新更多集数时，按最新 play_groups 幂等补齐（不影响附加备用线路）。 */
    private void ensureBrowseEpisodes(ExternalCatalogItem item) {
        List<Episode> parsed = parseEpisodes(item);
        List<ExternalEpisode> existingPrimary = externals.listEpisodesByCatalogItem(item.id()).stream()
                .filter(e -> item.sourceId().equals(e.sourceId()))
                .toList();
        if (existingPrimary.size() >= parsed.size() && hasSameKeys(existingPrimary, parsed)) {
            return;
        }
        for (var ep : parsed) {
            externals.insertCatalogEpisode(UUID.randomUUID(), item.id(), item.sourceId(),
                    ep.title(), ep.url(), ep.ordinal(), ep.lineName(), ep.lineRank(),
                    ep.episodeType());
        }
    }

    // ── 按需挂载外部 HTML 规则源备用线路（如 7sefun 七色B线）──

    public record ExtraLinesResult(boolean added, int addedEpisodes, String lineName,
                                   String matchedTitle, String message, BrowseEpisodes episodes) {}

    public ExtraLinesResult attachExtraLines(CurrentUser user, UUID itemId) {
        if (ruleEngine == null) {
            throw new ApiException(503, "RULE_ENGINE_UNAVAILABLE", "规则源引擎未启用。");
        }
        checkExtraLineRate(user);
        ExternalCatalogItem item = catalogItems.findItem(itemId).orElseThrow(
                () -> new ApiException(404, "ITEM_NOT_FOUND", "目录条目不存在。"));
        ensureBrowseEpisodes(item);

        List<ExternalSource> htmlSources = externals.listSources(true).stream()
                .filter(this::isHtmlRuleSource)
                .toList();
        if (htmlSources.isEmpty()) {
            return new ExtraLinesResult(false, 0, null, null, "暂无已启用的备用高清规则源。", browseEpisodes(user, itemId));
        }

        // 兼容首次挂载与连载追更刷新：即使已挂载备用源，也允许重新拉取最新剧集并幂等补齐新集数
        List<ExternalEpisode> currentEps = externals.listEpisodesByCatalogItem(itemId);
        boolean hadAnyBackup = htmlSources.stream()
                .anyMatch(s -> currentEps.stream().anyMatch(e -> s.id().equals(e.sourceId())));

        long now = System.currentTimeMillis();
        Long lastTry = extraLineItemCooldown.get(itemId);
        if (lastTry != null && now - lastTry < 15_000L) {
            return new ExtraLinesResult(false, 0, null, null,
                    "刚刚已检索过备用线路，请稍后再试。", browseEpisodes(user, itemId));
        }
        extraLineItemCooldown.put(itemId, now);

        ExtraSyncOutcome outcome = syncHtmlSourcesForItem(item, htmlSources, currentEps);

        BrowseEpisodes refreshed = browseEpisodes(user, itemId);
        if (outcome.newlyAdded() > 0) {
            String msg = hadAnyBackup
                    ? "已更新高清备用线路（新增 " + outcome.newlyAdded() + " 集，共 " + outcome.totalFetched() + " 集）。"
                    : "已加载高清备用线路（共 " + outcome.totalFetched() + " 集）。";
            return new ExtraLinesResult(true, outcome.newlyAdded(), outcome.lineName(), outcome.matchedTitle(), msg, refreshed);
        }
        if (hadAnyBackup && outcome.totalFetched() > 0) {
            return new ExtraLinesResult(false, 0, outcome.lineName(), outcome.matchedTitle(),
                    "高清备用线路已是最新（共 " + outcome.totalFetched() + " 集）。", refreshed);
        }
        String msg = outcome.lastFailure() != null
                ? "备用源请求波动，请稍后重试。"
                : "备用源暂未收录该番剧或暂无可播直连线路。";
        return new ExtraLinesResult(false, 0, null, null, msg, refreshed);
    }

    /**
     * 后台定时追更（由 Worker 在 catalog.sync 完成后调用）：
     * 找出已挂载备用高清线但主正片最大集数落后于主源目录的番剧，按批补齐最新集数；
     * 对同一主源集数已尝试过且无新增的条目在 6 小时内跳过，避免反复打扰上游。
     */
    public int refreshLaggingExtraLines(int maxItems) {
        if (ruleEngine == null || maxItems <= 0) return 0;
        List<ExternalSource> htmlSources = externals.listSources(true).stream()
                .filter(this::isHtmlRuleSource)
                .toList();
        if (htmlSources.isEmpty()) return 0;

        int queryLimit = Math.min(Math.max(maxItems * 3, 12), 60);
        List<UUID> candidateIds = jdbc.query("""
                SELECT c.id
                FROM external_catalog_items c
                JOIN external_episodes e
                  ON e.catalog_item_id = c.id
                 AND e.source_id <> c.source_id
                 AND e.episode_type = 'MAIN'
                GROUP BY c.id, c.episode_count, c.resource_updated_at
                HAVING MAX(e.ordinal) < c.episode_count
                ORDER BY c.resource_updated_at DESC NULLS LAST
                LIMIT ?
                """, (rs, i) -> rs.getObject(1, UUID.class), queryLimit);

        long now = System.currentTimeMillis();
        long noChangeCooldownMs = Duration.ofHours(6).toMillis();
        int refreshedCount = 0;
        int totalAdded = 0;

        for (UUID itemId : candidateIds) {
            if (refreshedCount >= maxItems) break;
            ExternalCatalogItem item = catalogItems.findItem(itemId).orElse(null);
            if (item == null) continue;
            AutoRefreshStamp prev = autoRefreshStamps.get(itemId);
            if (prev != null && prev.primaryEpisodeCount() == item.episodeCount()
                    && (now - prev.attemptedAtMs()) < noChangeCooldownMs) {
                continue;
            }
            List<ExternalEpisode> currentEps = externals.listEpisodesByCatalogItem(itemId);
            List<ExternalSource> attachedLaggingSources = htmlSources.stream()
                    .filter(s -> {
                        int maxOrd = currentEps.stream()
                                .filter(e -> s.id().equals(e.sourceId()) && !"EXTRA".equals(e.episodeType()))
                                .mapToInt(ExternalEpisode::ordinal)
                                .max().orElse(0);
                        return maxOrd > 0 && maxOrd < item.episodeCount();
                    })
                    .toList();
            if (attachedLaggingSources.isEmpty()) continue;

            ExtraSyncOutcome outcome = syncHtmlSourcesForItem(item, attachedLaggingSources, currentEps);
            autoRefreshStamps.put(itemId, new AutoRefreshStamp(item.episodeCount(), System.currentTimeMillis()));
            refreshedCount++;
            totalAdded += outcome.newlyAdded();
            if (refreshedCount < maxItems) {
                try {
                    Thread.sleep(300L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return totalAdded;
    }

    private record ExtraSyncOutcome(int newlyAdded, int totalFetched, String lineName,
                                    String matchedTitle, String lastFailure) {}

    private ExtraSyncOutcome syncHtmlSourcesForItem(ExternalCatalogItem item,
                                                    List<ExternalSource> targetSources,
                                                    List<ExternalEpisode> currentEps) {
        String bangumiNameCn = loadBangumiNameCn(item.bangumiSubjectId());
        List<String> targetTitles = new ArrayList<>();
        if (bangumiNameCn != null && !bangumiNameCn.isBlank()) targetTitles.add(bangumiNameCn);
        if (item.name() != null && !item.name().isBlank()) targetTitles.add(item.name());
        List<String> keywords = RuleLineMatcher.searchKeywords(bangumiNameCn, item.name());

        int newlyAdded = 0;
        int totalFetched = 0;
        String attachedLine = null;
        String matchedTitle = null;
        String lastFailure = null;
        int nextRank = currentEps.stream()
                .filter(e -> !item.sourceId().equals(e.sourceId()))
                .mapToInt(ExternalEpisode::lineRank)
                .max().orElse(9) + 1;

        for (ExternalSource source : targetSources) {
            String lineName = lineNameForRuleSource(source);
            java.util.Set<Integer> existingOrdinals = currentEps.stream()
                    .filter(e -> source.id().equals(e.sourceId()) && lineName.equals(e.lineName()))
                    .map(ExternalEpisode::ordinal)
                    .collect(java.util.stream.Collectors.toSet());
            int rank = currentEps.stream()
                    .filter(e -> source.id().equals(e.sourceId()) && lineName.equals(e.lineName()))
                    .mapToInt(ExternalEpisode::lineRank)
                    .findFirst()
                    .orElse(nextRank);
            try {
                RuleEngine.SearchResultItem hit = searchBestMatch(source, keywords, targetTitles);
                if (hit == null) continue;
                List<RuleEngine.EpisodeItem> parsed = ruleEngine.parseEpisodes(
                        source.rules(), source.baseUrl(), hit.url());
                if (parsed.isEmpty()) continue;

                int ordinal = 0;
                int addedForSource = 0;
                for (RuleEngine.EpisodeItem ep : parsed) {
                    if (ep.url() == null || ep.url().isBlank()) continue;
                    ordinal++;
                    String title = (ep.title() == null || ep.title().isBlank()) ? ("第" + ordinal + "集") : ep.title();
                    String type = EXTRA_PATTERN.matcher(title).find() ? "EXTRA" : "MAIN";
                    externals.insertCatalogEpisode(UUID.randomUUID(), item.id(), source.id(),
                            title, ep.url(), ordinal, lineName, rank, type);
                    if (!existingOrdinals.contains(ordinal)) {
                        addedForSource++;
                    }
                }
                if (ordinal > 0) {
                    totalFetched += ordinal;
                    newlyAdded += addedForSource;
                    attachedLine = lineName;
                    matchedTitle = hit.name();
                    if (existingOrdinals.isEmpty()) {
                        nextRank = Math.max(nextRank, rank + 1);
                    }
                }
            } catch (Exception e) {
                lastFailure = e.getMessage();
            }
        }
        return new ExtraSyncOutcome(newlyAdded, totalFetched, attachedLine, matchedTitle, lastFailure);
    }

    private RuleEngine.SearchResultItem searchBestMatch(ExternalSource source,
                                                        List<String> keywords,
                                                        List<String> targetTitles) {
        for (String kw : keywords) {
            List<RuleEngine.SearchResultItem> results = ruleEngine.search(source.rules(), source.baseUrl(), kw);
            var hit = RuleLineMatcher.findBestMatch(targetTitles, results);
            if (hit.isPresent()) {
                return hit.get();
            }
        }
        return null;
    }

    private boolean isHtmlRuleSource(ExternalSource source) {
        try {
            JsonNode rules = objectMapper.readTree(source.rules());
            return "html".equalsIgnoreCase(rules.path("searchMode").asText("html"))
                    && !rules.path("episodeListSelector").asText("").isBlank();
        } catch (Exception e) {
            return false;
        }
    }

    private static String lineNameForRuleSource(ExternalSource source) {
        String base = source.baseUrl() == null ? "" : source.baseUrl().toLowerCase();
        if (base.contains("7sefun")) {
            return "7sefun_mp4";
        }
        return "ext_" + source.id().toString().substring(0, 8);
    }

    private String loadBangumiNameCn(Long subjectId) {
        if (subjectId == null) return null;
        List<String> rows = jdbc.query(
                "SELECT name_cn FROM bangumi_subjects WHERE subject_id = ?",
                (rs, i) -> rs.getString("name_cn"), subjectId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void checkExtraLineRate(CurrentUser user) {
        UUID key = user == null ? new UUID(0L, 0L) : user.id();
        long now = System.currentTimeMillis();
        var window = extraLineRateWindows.computeIfAbsent(key, k -> new java.util.ArrayDeque<>());
        synchronized (window) {
            long cutoff = now - 60_000L;
            while (!window.isEmpty() && window.peekFirst() < cutoff) window.pollFirst();
            if (window.size() >= 12) {
                throw new ApiException(429, "EXTRA_LINE_RATE_LIMITED", "加载备用线路过于频繁，请稍后再试。");
            }
            window.addLast(now);
        }
    }

    private static boolean hasSameKeys(List<ExternalEpisode> existing, List<Episode> parsed) {
        if (existing.size() != parsed.size()) {
            return false;
        }
        java.util.Set<String> keys = new java.util.HashSet<>(existing.size() * 2);
        for (ExternalEpisode e : existing) {
            keys.add(e.lineName() + "#" + e.ordinal() + "#" + e.episodeUrl());
        }
        for (Episode p : parsed) {
            if (!keys.contains(p.lineName() + "#" + p.ordinal() + "#" + p.url())) {
                return false;
            }
        }
        return true;
    }

    // ── 物化 ──

    public record Materialized(UUID workId, boolean created) {}

    public Materialized materialize(CurrentUser user, UUID itemId) {
        return tx.execute(status -> {
            var fresh = catalogItems.lockItem(itemId).orElseThrow(
                    () -> new ApiException(404, "ITEM_NOT_FOUND", "目录条目不存在。"));
            if (fresh.workId() != null) return new Materialized(fresh.workId(), false);
            UUID wid = catalogService.createWorkId(user.id(), fresh.name(), fresh.remarks());
            if (externals.copyCatalogEpisodes(itemId, wid) == 0) {
                for (var ep : parseEpisodes(fresh)) {
                    externals.insertEpisode(UUID.randomUUID(), wid, fresh.sourceId(),
                            ep.title(), ep.url(), ep.ordinal(), ep.lineName(), ep.lineRank(),
                            ep.episodeType());
                }
            }
            catalogItems.markMaterialized(itemId, wid);
            if (domainEvents != null) {
                domainEvents.publish("catalog.work.created", DomainEventMessage.AGGREGATE_WORK,
                        wid, DomainEventMessage.ACTION_UPSERT);
                domainEvents.publish("external.anime_catalog.materialized",
                        DomainEventMessage.AGGREGATE_ANIME_CATALOG, itemId, DomainEventMessage.ACTION_UPSERT);
            }
            return new Materialized(wid, true);
        });
    }

    /**
     * 解析全部线路（M11）：每组按名称排序（含 m3u8 的排前），组内 名称$url#… 逐条。
     * 同一集号在各线路各存一行；EXTRA 识别 PV/预告/特典/OP/ED 等非正片。
     */
    record Episode(String title, String url, int ordinal, String lineName,
                   int lineRank, String episodeType) {}

    private static final java.util.regex.Pattern EXTRA_PATTERN = java.util.regex.Pattern.compile(
            "PV|预告|特典|花絮|OP|ED|片头|片尾|番外|彩蛋|CM|MENU|映像",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private List<Episode> parseEpisodes(ExternalCatalogItem item) {
        List<Episode> out = parsePlayGroups(objectMapper, item.playGroups());
        if (out.isEmpty()) {
            throw new ApiException(422, "NO_EPISODES", "该条目没有可解析的剧集地址");
        }
        return out;
    }

    static List<Episode> parsePlayGroups(ObjectMapper mapper, String playGroupsJson) {
        List<Episode> out = new ArrayList<>();
        try {
            var groups = mapper.readTree(playGroupsJson);
            var ordered = new ArrayList<JsonNode>();
            for (JsonNode g : groups) {
                if (g.path("from").asText().toLowerCase().contains("m3u8")) ordered.add(g);
            }
            for (JsonNode g : groups) {
                if (!ordered.contains(g)) ordered.add(g);
            }
            int rank = 0;
            for (JsonNode g : ordered) {
                String lineName = g.path("from").asText("line" + rank);
                int ordinal = 0;
                for (String seg : g.path("raw").asText().split("#")) {
                    String[] kv = seg.split("\\$", 2);
                    if (kv.length != 2 || kv[0].isBlank() || kv[1].isBlank()) continue;
                    ordinal++;
                    String type = EXTRA_PATTERN.matcher(kv[0]).find() ? "EXTRA" : "MAIN";
                    out.add(new Episode(kv[0], kv[1], ordinal, lineName, rank, type));
                }
                rank++;
            }
        } catch (Exception e) {
            throw new ApiException(422, "PLAY_GROUPS_INVALID", "线路数据无法解析：" + e.getMessage());
        }
        return out;
    }

    private void requireAdmin(CurrentUser user) {
        if (!user.isAdmin()) {
            throw new ApiException(403, "FORBIDDEN", "只有管理员可以管理资源目录。");
        }
    }

    // ── 游标（resource_updated_at, id）──

    private record Cursor(Instant updatedAt, UUID id) {}

    private static String encodeCursor(Instant t, UUID id) {
        return java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString((t.toString() + "|" + id).getBytes());
    }

    private static Cursor decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            // 首页哨兵：PG timestamptz 上限内的"最大"值（Long.MAX_VALUE/2 会溢出 PG 范围）
            return new Cursor(Instant.parse("9999-12-31T23:59:59Z"), new UUID(Long.MAX_VALUE, Long.MAX_VALUE));
        }
        try {
            String s = new String(java.util.Base64.getUrlDecoder().decode(cursor));
            int cut = s.lastIndexOf('|');
            return new Cursor(Instant.parse(s.substring(0, cut)), UUID.fromString(s.substring(cut + 1)));
        } catch (Exception e) {
            throw new ApiException(400, "BAD_CURSOR", "分页游标无效。");
        }
    }

    private static Instant coalesce(Instant a, Instant b) {
        return a != null ? a : b;
    }
}
