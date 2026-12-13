package com.mangashelf.external.manga;

import com.mangashelf.config.ApiException;
import com.mangashelf.external.provider.BilibiliReaderService;
import com.mangashelf.external.provider.MangaSectionsService;
import com.mangashelf.external.provider.MangaSource;
import com.mangashelf.external.provider.MangaSourceRegistry;
import com.mangashelf.identity.AuthUser;
import com.mangashelf.identity.CurrentUser;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 漫画数据源统一入口（M17）：元数据（榜单/搜索/详情）与阅读按源能力分发。
 * 源不支持的能力返回 409 + 明确原因，不做静默降级。
 */
@RestController
@Profile("api")
@RequestMapping("/api/v1/manga-sources")
public class MangaSourceController {

    private static final Logger log = LoggerFactory.getLogger(MangaSourceController.class);
    private static final Set<String> SYNOPSIS_SOURCES = Set.of("bilibili", "tencent", "copymanga");

    private final MangaSourceRegistry registry;
    private final MangaSectionsService sectionsService;
    private final BilibiliReaderService bilibili;
    private final MangaCatalogRepository catalog;

    public MangaSourceController(MangaSourceRegistry registry, MangaSectionsService sectionsService,
                                 BilibiliReaderService bilibili, MangaCatalogRepository catalog) {
        this.registry = registry;
        this.sectionsService = sectionsService;
        this.bilibili = bilibili;
        this.catalog = catalog;
    }

    @GetMapping
    public List<MangaSourceRegistry.SourceInfo> list() {
        return registry.describe();
    }

    @GetMapping("/{source}/rank")
    public List<MangaSource.RankItem> rank(@PathVariable String source,
                                           @RequestParam(defaultValue = "24") int limit) {
        MangaSource s = require(source, MangaSource.Capability.RANK);
        try {
            return s.rank(limit);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(502, "SOURCE_UNAVAILABLE", s.name() + " 请求失败：" + e.getMessage());
        }
    }

    /** 首页发现流分区（M24）：推荐/男生榜/女生榜/畅销榜等。 */
    @GetMapping("/{source}/sections")
    public List<MangaSource.Section> sections(@PathVariable String source,
                                              @RequestParam(defaultValue = "12") int limit) {
        MangaSource s = require(source, MangaSource.Capability.RANK);
        try {
            return sectionsService.get(s, limit);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(502, "SOURCE_UNAVAILABLE", s.name() + " 请求失败：" + e.getMessage());
        }
    }

    @GetMapping("/{source}/search")
    public List<MangaSource.SearchItem> search(@PathVariable String source,
                                               @RequestParam(required = false) String q,
                                               @RequestParam(defaultValue = "zh") String lang,
                                               @RequestParam(defaultValue = "24") int limit) {
        MangaSource s = require(source, MangaSource.Capability.SEARCH);
        try {
            List<MangaSource.SearchItem> items = s.search(q, "all".equals(lang) ? null : lang, limit);
            // 渐进式入库（manga-catalog-sync）：命中条目沉淀到目录，失败不影响搜索响应
            for (MangaSource.SearchItem item : items) {
                try {
                    catalog.upsert(UUID.randomUUID(), item.source(), item.id(), item.title(),
                            item.altTitle() == null ? "" : item.altTitle(),
                            item.coverUrl() == null ? "" : item.coverUrl(), "", List.of(), null);
                } catch (Exception ignore) {
                    // 入库失败不影响搜索
                }
            }
            return items;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(502, "SOURCE_UNAVAILABLE", s.name() + " 请求失败：" + e.getMessage());
        }
    }

    @GetMapping("/{source}/manga/{mangaId}")
    public MangaSource.Detail detail(@PathVariable String source, @PathVariable String mangaId,
                                     @RequestParam(defaultValue = "zh") String lang) {
        MangaSource s = require(source, MangaSource.Capability.DETAIL);
        try {
            MangaSource.Detail detail = s.detail(mangaId, "all".equals(lang) ? null : lang);
            // 详情按源和作品 ID 反哺目录。
            if (detail != null && detail.item() != null && detail.item().title() != null
                    && !detail.item().title().isBlank()) {
                String itemId = detail.item().id() == null || detail.item().id().isBlank()
                        ? mangaId : detail.item().id();
                boolean storeSynopsis = SYNOPSIS_SOURCES.contains(s.id());
                try {
                    Integer chapterCount = detail.chapters() == null || detail.chapters().isEmpty()
                            ? null : detail.chapters().size();
                    catalog.upsert(UUID.randomUUID(), s.id(), itemId, detail.item().title(),
                            detail.item().altTitle() == null ? "" : detail.item().altTitle(),
                            detail.item().coverUrl() == null ? "" : detail.item().coverUrl(),
                            detail.status() == null ? "" : detail.status(),
                            detail.tags() == null ? List.of() : detail.tags(),
                            chapterCount, storeSynopsis ? detail.description() : null);
                } catch (Exception e) {
                    log.warn("漫画来源 {} 的详情回写失败（{}）", s.id(), e.getClass().getSimpleName());
                }
                if (storeSynopsis && (detail.description() == null || detail.description().isBlank())) {
                    try {
                        var synopsis = catalog.synopsis(s.id(), itemId);
                        if (synopsis.isPresent()) {
                            var saved = synopsis.get();
                            return new MangaSource.Detail(detail.item(), saved.text(), detail.status(), detail.year(),
                                    detail.tags(), detail.chapters(), saved.bangumiSubjectId());
                        }
                    } catch (Exception e) {
                        log.warn("漫画来源 {} 的目录简介读取失败（{}）", s.id(), e.getClass().getSimpleName());
                    }
                }
            }
            return detail;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(502, "SOURCE_UNAVAILABLE", s.name() + " 请求失败：" + e.getMessage());
        }
    }

    @GetMapping("/{source}/chapter/{chapterId}/pages")
    public MangaSource.Pages pages(@PathVariable String source, @PathVariable String chapterId) {
        MangaSource s = require(source, MangaSource.Capability.READ);
        try {
            return s.pages(chapterId);
        } catch (ApiException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(502, "SOURCE_UNAVAILABLE", s.name() + " 请求已中断");
        } catch (Exception e) {
            log.warn("{} 章节 {} 请求失败", s.name(), chapterId, e);
            throw new ApiException(502, "SOURCE_UNAVAILABLE", s.name() + " 请求失败："
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** 题材清单（可选能力；空列表表示源不支持题材浏览）。 */
    @GetMapping("/{source}/genres")
    public List<String> genres(@PathVariable String source) {
        return require(source, MangaSource.Capability.SEARCH).genres();
    }

    /** 按题材获取作品列表。 */
    @GetMapping("/{source}/genre/{name}")
    public List<MangaSource.SearchItem> byGenre(@PathVariable String source,
                                                @PathVariable String name,
                                                @RequestParam(defaultValue = "zh") String lang,
                                                @RequestParam(defaultValue = "24") int limit) {
        MangaSource s = require(source, MangaSource.Capability.SEARCH);
        try {
            return s.searchByGenre(name, "all".equals(lang) ? null : lang,
                    Math.min(Math.max(limit, 1), 60));
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(502, "SOURCE_UNAVAILABLE", s.name() + " 请求失败：" + e.getMessage());
        }
    }

    @GetMapping("/capture/{sessionId}")
    public MangaSource.Pages capture(@PathVariable String sessionId) {
        throw new ApiException(410, "CAPTURE_REPLACED", "章节已改为按需加载，请重新打开章节");
    }

    @GetMapping("/bilibili/chapter/{chapterId}/image/{ordinal}")
    public ResponseEntity<byte[]> bilibiliImage(@AuthUser CurrentUser user,
            @PathVariable String chapterId, @PathVariable int ordinal, @RequestParam("v") String version,
            HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        BilibiliReaderService.PageImage image = bilibili.image(chapterId, ordinal, version);
        return ResponseEntity.ok().header("Content-Type", image.contentType())
                .header("Cache-Control", "private, no-store")
                .header("X-Content-Type-Options", "nosniff")
                .header("X-MangaShelf-Cache", image.cacheHit() ? "HIT" : "MISS")
                .body(image.bytes());
    }

    private MangaSource require(String sourceId, MangaSource.Capability cap) {
        MangaSource s = registry.find(sourceId).orElseThrow(
                () -> new ApiException(404, "SOURCE_NOT_FOUND", "漫画源不存在：" + sourceId));
        if (!s.capabilities().contains(cap)) {
            throw new ApiException(409, "SOURCE_CAPABILITY_UNAVAILABLE",
                    s.name() + " 不支持该能力（" + cap + "）。");
        }
        return s;
    }
}
