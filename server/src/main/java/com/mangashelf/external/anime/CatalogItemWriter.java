package com.mangashelf.external.anime;

import com.mangashelf.catalog.CatalogService;
import com.mangashelf.external.provider.CatalogRanking;
import com.mangashelf.external.provider.TagNormalizer;
import com.mangashelf.ingestion.DomainEventMessage;
import com.mangashelf.ingestion.DomainEventPublisher;
import org.jsoup.Jsoup;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 资源站条目落目录层的共用写入（M8 同步 / M9 反查共用）。
 * play_groups 保留线路原文 JSON 数组：[{from, raw}]。
 * 当条目已物化入书库（work_id 非空）或已有浏览态剧集记录时，自动将新集数幂等追加到 external_episodes。
 */
@Component
public class CatalogItemWriter {

    private final ExternalCatalogRepository catalogItems;
    private final ExternalRepository externals;
    private final CatalogService catalogService;
    private final ObjectMapper objectMapper;

    private final DomainEventPublisher domainEvents;
    private final TransactionTemplate tx;

    @Autowired
    public CatalogItemWriter(ExternalCatalogRepository catalogItems, ExternalRepository externals,
                             CatalogService catalogService, ObjectMapper objectMapper,
                             @Nullable DomainEventPublisher domainEvents, @Nullable TransactionTemplate tx) {
        this.catalogItems = catalogItems;
        this.externals = externals;
        this.catalogService = catalogService;
        this.objectMapper = objectMapper;
        this.domainEvents = domainEvents;
        this.tx = tx;
    }

    public CatalogItemWriter(ExternalCatalogRepository catalogItems, ExternalRepository externals,
                             CatalogService catalogService, ObjectMapper objectMapper) {
        this(catalogItems, externals, catalogService, objectMapper, null, null);
    }

    CatalogItemWriter(ExternalCatalogRepository catalogItems, ObjectMapper objectMapper) {
        this(catalogItems, null, null, objectMapper);
    }

    /** 写入一条 MacCMS vod 条目，返回条目集数（用于统计）。 */
    public int upsertVod(UUID sourceId, JsonNode v) {
        String playFrom = v.path("vod_play_from").asText("");
        String playUrl = v.path("vod_play_url").asText("");
        var groups = objectMapper.createArrayNode();
        String[] froms = playFrom.split("\\$\\$\\$");
        String[] urlGroups = playUrl.split("\\$\\$\\$");
        int episodeCount = 0;
        for (int i = 0; i < urlGroups.length; i++) {
            var g = objectMapper.createObjectNode();
            g.put("from", i < froms.length ? froms[i] : "line" + i);
            g.put("raw", urlGroups[i]);
            groups.add(g);
            episodeCount = Math.max(episodeCount, urlGroups[i].split("#").length);
        }
        String groupsJson = groups.toString();
        String remarks = v.path("vod_remarks").asText("");
        String name = v.path("vod_name").asText();
        int categoryId = v.path("type_id").asInt();
        List<String> tags = TagNormalizer.parseDelimited(
                v.path("vod_class").asText(""),
                v.path("vod_tag").asText(""));
        Integer releaseYear = TagNormalizer.parseYear(v.path("vod_year").asText(""));
        CatalogRanking.RegionInfo region = CatalogRanking.fromVodArea(
                v.path("vod_area").asText(""), categoryId, name, tags);
        Double sourceScore = CatalogRanking.parseVodScore(v);
        int sourceHits = CatalogRanking.parseVodHits(v);
        int totalEpisodes = episodeCount;
        Supplier<ExternalCatalogRepository.UpsertedItem> write = () -> {
            var item = catalogItems.upsert(sourceId, v.path("vod_id").asLong(), name,
                    v.path("vod_pic").asText(""), remarks,
                    categoryId, v.path("type_name").asText(""),
                    playFrom, groupsJson, totalEpisodes, parseTime(v.path("vod_time").asText("")),
                    tags, releaseYear, region.region(), region.confidence(), sourceScore, sourceHits, sourceSummary(v));
            if (domainEvents != null && item != null && item.prevEpisodeCount() != null
                    && item.episodeCount() > item.prevEpisodeCount() && item.hasWatchingFavorites()) {
                domainEvents.publish("external.anime_catalog.episodes_updated",
                        DomainEventMessage.AGGREGATE_ANIME_CATALOG, item.id(),
                        DomainEventMessage.ACTION_UPSERT, null, item.episodeCount());
            }
            return item;
        };
        var upserted = tx == null ? write.get() : tx.execute(status -> write.get());
        if (externals != null && upserted != null) {
            syncExistingEpisodesIfNeeded(sourceId, upserted, groupsJson, remarks);
        }
        return episodeCount;
    }

    static String sourceSummary(JsonNode vod) {
        String summary = Jsoup.parse(vod.path("vod_content").asText("")).text().strip();
        return summary.isBlank() ? Jsoup.parse(vod.path("vod_blurb").asText("")).text().strip() : summary;
    }

    private void syncExistingEpisodesIfNeeded(UUID sourceId, ExternalCatalogRepository.UpsertedItem item,
                                              String groupsJson, String remarks) {
        try {
            if (item.workId() != null) {
                List<ExternalCatalogService.Episode> parsed =
                        ExternalCatalogService.parsePlayGroups(objectMapper, groupsJson);
                for (var ep : parsed) {
                    externals.insertEpisode(UUID.randomUUID(), item.workId(), sourceId,
                            ep.title(), ep.url(), ep.ordinal(), ep.lineName(), ep.lineRank(),
                            ep.episodeType());
                }
                if (catalogService != null && !remarks.isBlank()) {
                    catalogService.updateWorkDescription(item.workId(), remarks);
                }
            }
            if (externals.hasCatalogEpisodes(item.id())) {
                List<ExternalCatalogService.Episode> parsed =
                        ExternalCatalogService.parsePlayGroups(objectMapper, groupsJson);
                for (var ep : parsed) {
                    externals.insertCatalogEpisode(UUID.randomUUID(), item.id(), sourceId,
                            ep.title(), ep.url(), ep.ordinal(), ep.lineName(), ep.lineRank(),
                            ep.episodeType());
                }
            }
        } catch (Exception ignored) {
            // 单条剧集追更异常不中断目录整体同步
        }
    }

    private static Instant parseTime(String s) {
        try {
            return LocalDateTime.parse(s.replace(" ", "T")).atOffset(ZoneOffset.ofHours(8)).toInstant();
        } catch (Exception e) {
            return null;
        }
    }
}
