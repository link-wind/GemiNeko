package com.mangashelf.external.discovery;

import com.mangashelf.config.ApiException;
import com.mangashelf.identity.AuthUser;
import com.mangashelf.identity.CurrentUser;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 全站番剧/漫画评分重算与跨源评分补齐管理入口（拆自原 ExternalController）。 */
@RestController
@RequestMapping("/api/v1")
@Validated
public class CatalogRankingController {

    private final CatalogRankingService ranking;

    public CatalogRankingController(CatalogRankingService ranking) {
        this.ranking = ranking;
    }

    /** 管理员：立即重算全站番剧与漫画的跨源地区传播、贝叶斯评分与综合推荐分。 */
    @PostMapping("/admin/catalog-ranking/recompute")
    public CatalogRankingService.RecomputeStats recomputeRanking(@AuthUser CurrentUser user) {
        if (!user.isAdmin()) {
            throw new ApiException(403, "FORBIDDEN", "仅管理员可执行推荐分重算。");
        }
        return ranking.recomputeAll();
    }

    /** 管理员：批量补齐番剧 Bangumi + AniList 真实评分与地区（支持断点续跑）。 */
    @PostMapping("/admin/catalog-ranking/enrich-anime")
    public CatalogRankingService.AnimeEnrichStats enrichAnimeRanking(
            @AuthUser CurrentUser user,
            @RequestParam(defaultValue = "80") int limit) {
        if (!user.isAdmin()) {
            throw new ApiException(403, "FORBIDDEN", "仅管理员可执行番剧评分与地区补齐。");
        }
        return ranking.enrichAnimeRatingsAndRegions(limit);
    }

    /** 管理员：批量补齐漫画哔哩官方分地区/人气 + Bangumi 书籍 + AniList Manga 真实评分与地区。 */
    @PostMapping("/admin/catalog-ranking/enrich-manga")
    public CatalogRankingService.MangaEnrichStats enrichMangaRanking(
            @AuthUser CurrentUser user,
            @RequestParam(defaultValue = "80") int limit,
            @RequestParam(defaultValue = "true") boolean bilibiliAreas,
            @RequestParam(defaultValue = "25") int bilibiliPages) {
        if (!user.isAdmin()) {
            throw new ApiException(403, "FORBIDDEN", "仅管理员可执行漫画地区与评分补齐。");
        }
        return ranking.enrichMangaRatingsAndRegions(limit, bilibiliAreas, bilibiliPages);
    }
}
