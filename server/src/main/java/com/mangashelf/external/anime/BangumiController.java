package com.mangashelf.external.anime;

import com.mangashelf.config.ApiException;
import com.mangashelf.external.provider.CoverResponseSupport;
import com.mangashelf.identity.AuthUser;
import com.mangashelf.identity.CurrentUser;
import com.mangashelf.identity.OptionalAuthUser;
import com.mangashelf.ingestion.Job;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;

/** Bangumi 同步/补齐、高清封面/横幅代理、新番时刻表与 ICS 订阅入口（拆自原 ExternalController）。 */
@RestController
@RequestMapping("/api/v1")
@Validated
public class BangumiController {

    private final ExternalCatalogService catalog;
    private final BangumiService bangumi;

    public BangumiController(ExternalCatalogService catalog, BangumiService bangumi) {
        this.catalog = catalog;
        this.bangumi = bangumi;
    }

    @PostMapping("/admin/bangumi-sync")
    public Job triggerBangumiSync(@AuthUser CurrentUser user) {
        return catalog.triggerBangumiSync(user);
    }

    @GetMapping("/admin/bangumi-sync")
    public Job bangumiSyncStatus(@AuthUser CurrentUser user) {
        return catalog.bangumiSyncStatus(user);
    }

    /** 按需补齐 Bangumi v0 条目详情元数据（tags / air_date / air_time / studio / media_type / summary）。 */
    @PostMapping("/admin/bangumi-enrich")
    public BangumiService.EnrichStats enrichBangumi(@AuthUser CurrentUser user,
                                                    @RequestParam(defaultValue = "80") int limit,
                                                    @RequestParam(defaultValue = "false") boolean force) {
        if (!user.isAdmin()) {
            throw new ApiException(403, "FORBIDDEN", "仅管理员可执行元数据补齐。");
        }
        return bangumi.enrichSubjectsMetadata(limit, force);
    }

    /** 管理员批量补齐高清横幅（AniList 1900×400）与热门未关联动画高清封面。 */
    @PostMapping("/admin/anime-hd-enrich")
    public BangumiService.HdEnrichStats enrichAnimeHdAssets(
            @AuthUser CurrentUser user,
            @RequestParam(defaultValue = "60") int banners,
            @RequestParam(name = "catalog", defaultValue = "60") int catalogLimit) {
        if (!user.isAdmin()) {
            throw new ApiException(403, "FORBIDDEN", "仅管理员可执行高清横幅与封面补齐。");
        }
        return bangumi.batchEnrichHdAssets(banners, catalogLimit);
    }

    /** 高清宽幅横幅代理：/bangumi-banners/{subjectId}（仅读库内白名单 banner_url，防 SSRF），持久化缓存 + ETag/304。 */
    @GetMapping("/bangumi-banners/{subjectId}")
    public ResponseEntity<byte[]> bangumiBanner(
            @OptionalAuthUser CurrentUser user,
            @PathVariable long subjectId,
            @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch)
            throws Exception {
        BangumiService.Cover banner = bangumi.fetchBanner(subjectId);
        if (banner == null) {
            return ResponseEntity.notFound().build();
        }
        return CoverResponseSupport.serveCover(banner.bytes(), banner.contentType(), ifNoneMatch);
    }

    /** Bangumi 封面代理：/bangumi-covers/{subjectId}（不接收任意 URL）；支持持久化缓存与 ETag/304。 */
    @GetMapping("/bangumi-covers/{subjectId}")
    public ResponseEntity<byte[]> bangumiCover(
            @OptionalAuthUser CurrentUser user,
            @PathVariable long subjectId,
            @RequestParam(defaultValue = "common") String size,
            @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch)
            throws Exception {
        BangumiService.Cover cover = bangumi.fetchCover(subjectId, size);
        if (cover == null) {
            return ResponseEntity.notFound().build();
        }
        return CoverResponseSupport.serveCover(cover.bytes(), cover.contentType(), ifNoneMatch);
    }

    /** 新番时刻表（支持按季度筛选），公开可读。 */
    @GetMapping("/calendar")
    public List<BangumiService.CalendarEntry> calendar(@OptionalAuthUser CurrentUser user,
                                                       @RequestParam(required = false) String season) {
        return bangumi.calendar(season);
    }

    /** 可选季度列表，公开可读。 */
    @GetMapping("/calendar/seasons")
    public List<BangumiService.SeasonOption> calendarSeasons() {
        return bangumi.calendarSeasons();
    }

    /** 追番日历 .ics 订阅（RFC 5545）：支持全本季或登录态 onlyMine=true（仅本人收藏的本季追番）。 */
    @GetMapping(value = "/calendar/ics", produces = "text/calendar; charset=utf-8")
    public ResponseEntity<String> calendarIcs(@OptionalAuthUser CurrentUser user,
                                              @RequestParam(defaultValue = "false") boolean onlyMine,
                                              @RequestParam(defaultValue = "false") boolean coveredOnly) {
        List<BangumiService.CalendarEntry> entries = bangumi.calendar();
        String calName = "GemiNeko 新番时刻表";
        if (onlyMine) {
            if (user == null || user.isGuest()) {
                throw new ApiException(401, "UNAUTHENTICATED", "导出个人追番日历需要登录或携带 API Token。");
            }
            Set<String> favIds = catalog.listFavoriteCatalogIds(user.id());
            entries = entries.stream()
                    .filter(e -> e.catalogItemId() != null && favIds.contains(e.catalogItemId()))
                    .toList();
            calName = "GemiNeko 我的追番表";
        } else if (coveredOnly) {
            entries = entries.stream().filter(BangumiService.CalendarEntry::covered).toList();
            calName = "GemiNeko 可播新番表";
        }
        String ics = BangumiService.buildCalendarIcs(entries, calName);
        return ResponseEntity.ok()
                .header("Content-Type", "text/calendar; charset=utf-8")
                .header("Content-Disposition", "inline; filename=\"gemineko-schedule.ics\"")
                .header("Cache-Control", onlyMine ? "private, max-age=300" : "public, max-age=1800")
                .body(ics);
    }
}
