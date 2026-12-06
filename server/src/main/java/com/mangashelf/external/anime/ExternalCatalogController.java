package com.mangashelf.external.anime;

import com.mangashelf.external.provider.CoverCacheService;
import com.mangashelf.external.provider.CoverResponseSupport;
import com.mangashelf.identity.AuthUser;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.identity.OptionalAuthUser;
import com.mangashelf.ingestion.Job;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 外部番剧资源目录查询、同步、点播物化与目录封面代理入口（拆自原 ExternalController）。 */
@RestController
@RequestMapping("/api/v1")
@Validated
public class ExternalCatalogController {

    private final ExternalCatalogService catalog;
    private final CoverCacheService coverCache;

    public ExternalCatalogController(ExternalCatalogService catalog, CoverCacheService coverCache) {
        this.catalog = catalog;
        this.coverCache = coverCache;
    }

    public record SyncRequest(@NotNull UUID sourceId, List<Integer> categories, String mode, Integer hours) {}

    @PostMapping("/admin/catalog-sync")
    public ExternalCatalogService.SyncStarted triggerSync(@AuthUser CurrentUser user,
                                                          @Valid @RequestBody SyncRequest request) {
        return catalog.triggerSync(user, request.sourceId(), request.categories(), request.mode(), request.hours());
    }

    @GetMapping("/admin/catalog-sync")
    public Job syncStatus(@AuthUser CurrentUser user, @RequestParam UUID sourceId) {
        return catalog.syncStatus(user, sourceId);
    }

    @GetMapping("/catalog-items")
    public ExternalCatalogService.CatalogItemPage catalogItems(
            @OptionalAuthUser CurrentUser user,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "24") int limit,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) UUID sourceId,
            @RequestParam(required = false) Integer categoryId,
            @RequestParam(required = false) String region,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) String genre,
            @RequestParam(required = false) Boolean season,
            @RequestParam(required = false) String year,
            @RequestParam(required = false) Integer page) {
        return catalog.listItems(cursor, limit, q, sourceId, categoryId, status, sort, genre, season, year, region, page);
    }

    @GetMapping("/catalog-items/genres")
    public List<ExternalCatalogRepository.GenreStat> catalogGenres(@OptionalAuthUser CurrentUser user) {
        return catalog.listGenres();
    }

    /** 目录条目封面代理：/catalog-covers/{itemId}（仅查库内 URL，防 SSRF），持久化缓存 + ETag/304。 */
    @GetMapping("/catalog-covers/{itemId}")
    public ResponseEntity<byte[]> catalogCover(
            @OptionalAuthUser CurrentUser user,
            @PathVariable UUID itemId,
            @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch) {
        if (coverCache == null) {
            return ResponseEntity.notFound().build();
        }
        CoverCacheService.CoverData cover = coverCache.fetchCatalogCover(itemId);
        if (cover == null) {
            return ResponseEntity.notFound().build();
        }
        return CoverResponseSupport.serveCover(cover.bytes(), cover.contentType(), ifNoneMatch);
    }

    @GetMapping("/catalog-items/{id}/episodes")
    public ExternalCatalogService.BrowseEpisodes browseEpisodes(@OptionalAuthUser CurrentUser user,
                                                                @PathVariable UUID id,
                                                                @RequestParam(required = false) UUID episodeId) {
        return catalog.browseEpisodes(user, id, episodeId);
    }

    @PostMapping("/catalog-items/{id}/extra-lines")
    public ExternalCatalogService.ExtraLinesResult attachExtraLines(@OptionalAuthUser CurrentUser user,
                                                                    @PathVariable UUID id) {
        return catalog.attachExtraLines(user, id);
    }

    @GetMapping("/catalog-items/{id}/play-target")
    public Map<String, Object> browsePlayTarget(@OptionalAuthUser CurrentUser user, @PathVariable UUID id) {
        UUID episodeId = catalog.browsePlayTarget(user, id);
        return episodeId == null ? Map.of() : Map.of("episodeId", episodeId);
    }

    @GetMapping("/catalog-items/{id}")
    public ExternalCatalogService.CatalogDetail catalogItemDetail(@OptionalAuthUser CurrentUser user,
                                                                  @PathVariable UUID id) {
        return catalog.itemDetail(user, id);
    }

    @PostMapping("/catalog-items/{id}/materialize")
    public ExternalCatalogService.Materialized materialize(@AuthUser CurrentUser user,
                                                           @PathVariable UUID id) {
        return catalog.materialize(user, id);
    }
}
