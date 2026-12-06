package com.mangashelf.external.cinema;

import com.mangashelf.external.provider.CoverCacheService;
import com.mangashelf.external.provider.CoverResponseSupport;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 影视专区公开只读控制器（访客免登录可访问：能力声明、三通道发现、安全海报代理、多源搜索与详情）。 */
@RestController
@RequestMapping("/api/v1/cinema")
@Validated
public class CinemaController {

    private final CinemaAggregationService aggregation;
    private final DoubanCinemaService douban;
    private final TmdbCinemaService tmdb;

    public CinemaController(CinemaAggregationService aggregation,
                            DoubanCinemaService douban,
                            TmdbCinemaService tmdb) {
        this.aggregation = aggregation;
        this.douban = douban;
        this.tmdb = tmdb;
    }

    @GetMapping("/capabilities")
    public CinemaAggregationService.Capabilities capabilities() {
        return aggregation.capabilities();
    }

    @GetMapping("/sources")
    public Map<String, Object> sources(@RequestParam(defaultValue = "false") boolean includeAdult) {
        List<CinemaSource.CinemaSourcePublic> items = aggregation.publicSources(includeAdult);
        return Map.of("items", items);
    }

    @GetMapping("/sources/{sourceKey}/categories")
    public Map<String, Object> categories(@PathVariable String sourceKey,
                                          @RequestParam(defaultValue = "false") boolean includeAdult) {
        return Map.of("items", aggregation.categories(sourceKey, includeAdult));
    }

    @GetMapping("/sources/{sourceKey}/latest")
    public MacCmsClient.PageResult latest(@PathVariable String sourceKey,
                                          @RequestParam(required = false) Integer typeId,
                                          @RequestParam(defaultValue = "1") int page,
                                          @RequestParam(defaultValue = "false") boolean includeAdult) {
        return aggregation.latest(sourceKey, typeId, page, includeAdult);
    }

    @GetMapping("/search")
    public CinemaAggregationService.SearchResponse search(@RequestParam String q,
                                                          @RequestParam(required = false) String sources,
                                                          @RequestParam(defaultValue = "false") boolean includeAdult) {
        return aggregation.search(q, sources, includeAdult);
    }

    @GetMapping("/sources/{sourceKey}/items/{vodId}")
    public MacCmsClient.VodDetail detail(@PathVariable String sourceKey,
                                         @PathVariable String vodId,
                                         @RequestParam(defaultValue = "false") boolean includeAdult) {
        return aggregation.detail(sourceKey, vodId, includeAdult);
    }

    @GetMapping("/douban/tags")
    public DoubanCinemaService.DoubanTagsResult doubanTags(@RequestParam(defaultValue = "movie") String type) {
        return douban.tagsWithType(type);
    }

    @GetMapping("/douban/discover")
    public DoubanCinemaService.DoubanDiscoverPage doubanDiscover(
            @RequestParam(defaultValue = "movie") String type,
            @RequestParam(defaultValue = "热门") String tag,
            @RequestParam(defaultValue = "recommend") String sort,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int limit) {
        return douban.discover(type, tag, sort, page, limit);
    }

    @GetMapping("/douban-poster")
    public ResponseEntity<byte[]> doubanPoster(
            @RequestParam String url,
            @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch) {
        CoverCacheService.CoverData cover = douban.fetchPoster(url);
        if (cover == null) {
            return ResponseEntity.notFound().build();
        }
        return CoverResponseSupport.serveCover(cover.bytes(), cover.contentType(), ifNoneMatch);
    }

    @GetMapping("/tmdb/genres")
    public TmdbCinemaService.TmdbGenresResult tmdbGenres(@RequestParam(defaultValue = "movie") String type) {
        return tmdb.genresWithType(type);
    }

    @GetMapping("/tmdb/discover")
    public TmdbCinemaService.TmdbDiscoverPage tmdbDiscover(
            @RequestParam(defaultValue = "movie") String type,
            @RequestParam(defaultValue = "trending") String feed,
            @RequestParam(required = false) Integer genre,
            @RequestParam(required = false) Integer year,
            @RequestParam(defaultValue = "popularity") String sort,
            @RequestParam(defaultValue = "1") int page) {
        return tmdb.discover(type, feed, genre, year, sort, page);
    }

    @GetMapping("/tmdb-poster")
    public ResponseEntity<byte[]> tmdbPoster(
            @RequestParam String path,
            @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch) {
        CoverCacheService.CoverData cover = tmdb.fetchPoster(path);
        if (cover == null) {
            return ResponseEntity.notFound().build();
        }
        return CoverResponseSupport.serveCover(cover.bytes(), cover.contentType(), ifNoneMatch);
    }
}
