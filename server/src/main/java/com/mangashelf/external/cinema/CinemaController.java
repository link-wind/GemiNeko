package com.mangashelf.external.cinema;

import com.mangashelf.external.provider.CoverCacheService;
import com.mangashelf.external.provider.CoverResponseSupport;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.InitBinder;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.beans.PropertyEditorSupport;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** 影视专区公开只读控制器（访客免登录可访问：能力声明、三通道发现、安全海报代理、多源搜索、详情与受控 HLS 清洗代理）。 */
@RestController
@RequestMapping("/api/v1/cinema")
@Validated
public class CinemaController {

    private static final MediaType HLS_MEDIA_TYPE = MediaType.parseMediaType("application/vnd.apple.mpegurl;charset=UTF-8");

    private final CinemaAggregationService aggregation;
    private final DoubanCinemaService douban;
    private final TmdbCinemaService tmdb;
    private final CinemaHlsProxyService hlsProxy;

    public CinemaController(CinemaAggregationService aggregation,
                            DoubanCinemaService douban,
                            TmdbCinemaService tmdb,
                            CinemaHlsProxyService hlsProxy) {
        this.aggregation = aggregation;
        this.douban = douban;
        this.tmdb = tmdb;
        this.hlsProxy = hlsProxy;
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

    @GetMapping(path = "/search/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter searchStream(@RequestParam(required = false) String q,
                                   @RequestParam(required = false) String sources,
                                   @RequestParam(defaultValue = "false") boolean includeAdult,
                                   HttpServletResponse response) {
        SseEmitter emitter = aggregation.searchStream(q, sources, includeAdult);
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        return emitter;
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

    // 只约束详情路径变量。非法格式和溢出交由服务层统一拒绝，避免绑定失败落入通用 500。
    @InitBinder("tmdbId")
    void bindTmdbId(WebDataBinder binder) {
        binder.registerCustomEditor(long.class, new PropertyEditorSupport() {
            @Override
            public void setAsText(String text) {
                try {
                    setValue(text != null && text.matches("[0-9]+") ? Long.parseLong(text) : 0L);
                } catch (NumberFormatException e) {
                    setValue(0L);
                }
            }
        });
    }

    @GetMapping("/tmdb/{type}/{tmdbId}")
    public TmdbCinemaService.TmdbDetail tmdbDetail(@PathVariable String type, @PathVariable long tmdbId) {
        return tmdb.detail(type, tmdbId);
    }

    @GetMapping("/tmdb-poster")
    public ResponseEntity<byte[]> tmdbPoster(
            @RequestParam String path,
            @RequestParam(required = false) String size,
            @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch) {
        CoverCacheService.CoverData cover = tmdb.fetchPoster(path, size);
        if (cover == null) {
            return ResponseEntity.notFound().build();
        }
        return CoverResponseSupport.serveCover(cover.bytes(), cover.contentType(), ifNoneMatch);
    }

    @GetMapping("/hls/playlist")
    public ResponseEntity<String> hlsPlaylist(
            @RequestParam String sourceKey,
            @RequestParam String vodId,
            @RequestParam(defaultValue = "0") int line,
            @RequestParam(defaultValue = "0") int ep,
            @RequestParam(defaultValue = "true") boolean adFilter,
            @RequestParam(defaultValue = "false") boolean includeAdult) {
        CinemaHlsProxyService.PlaylistResponse resp =
                hlsProxy.fetchEpisodePlaylist(sourceKey, vodId, line, ep, adFilter, includeAdult);
        return buildPlaylistResponse(resp);
    }

    @GetMapping("/hls/variant")
    public ResponseEntity<String> hlsVariant(@RequestParam String token) {
        CinemaHlsProxyService.PlaylistResponse resp = hlsProxy.fetchVariantPlaylist(token);
        return buildPlaylistResponse(resp);
    }

    private static ResponseEntity<String> buildPlaylistResponse(CinemaHlsProxyService.PlaylistResponse resp) {
        return ResponseEntity.ok()
                .contentType(HLS_MEDIA_TYPE)
                .cacheControl(CacheControl.maxAge(Duration.ofSeconds(60)).cachePrivate())
                .header("X-Cinema-Ad-Removed", String.valueOf(resp.removedSegments()))
                .header("X-Cinema-Ad-Duration-Sec", String.valueOf(resp.removedDurationSec()))
                .header("X-Cinema-Ad-Filter", resp.filterState())
                .body(resp.content());
    }
}
