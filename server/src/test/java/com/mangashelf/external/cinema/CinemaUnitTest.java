package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;
import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.GlobalExceptionHandler;
import com.mangashelf.config.MangaShelfProperties;
import com.mangashelf.config.ProviderResilienceGuard;
import com.mangashelf.external.provider.CoverCacheService;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.AsyncEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 影视专区 Phase 1 核心单测：
 * - SSRF 校验（含私网/环回/CGNAT/ULA/内嵌凭据与重定向拦截）
 * - MacCMS V10 线路解析、分类/最新/详情与超限响应防护
 * - 多源并发聚合搜索（局部超时预算与相关性/M3U8 排序）
 * - 豆瓣与 TMDB 发现、海报白名单防 SSRF 与未配 Key 503 / 密钥零泄漏
 */
class CinemaUnitTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private ExternalHttpClients httpClients;
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        httpClients = new ExternalHttpClients();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (httpClients != null) {
            httpClients.close();
        }
    }

    @Test
    void uriValidatorBlocksPrivateLoopbackCgnatUlaAndCredentials() {
        CinemaUriValidator validator = new CinemaUriValidator();
        List<String> unsafe = List.of(
                "http://127.0.0.1/api.php/provide/vod",
                "http://localhost:8080/api.php/provide/vod",
                "http://localhost./api.php/provide/vod",
                "http://foo.internal./api",
                "http://foo.local./api",
                "http://10.0.0.1/api",
                "http://169.254.169.254/latest/meta-data/",
                "http://192.168.1.2/api",
                "http://198.18.0.1/api",
                "http://100.64.0.1/api",
                "http://[fc00::1]/api",
                "http://[::1]/api",
                "http://[::127.0.0.1]/api",
                "http://[64:ff9b::169.254.169.254]/api",
                "http://[2002:7f00:0001::1]/api",
                "http://foo.internal/api",
                "http://user:secret@93.184.216.34/api",
                "https://93.184.216.34/api#frag",
                "file:///etc/passwd",
                "ftp://93.184.216.34/vod"
        );
        for (String url : unsafe) {
            assertThrows(ApiException.class, () -> validator.parseAndValidate(url, "apiUrl"),
                    "应当拦截非法或内网地址：" + url);
        }
        // 合法公网 IP 字面量无需外部 DNS 即可通过校验，且大写协议头规范化为小写
        URI valid = validator.parseAndValidate("HTTPS://93.184.216.34/api.php/provide/vod", "apiUrl");
        assertEquals("https", valid.getScheme());
        assertTrue(valid.toString().startsWith("https://"));
    }

    @Test
    void macCmsPlayLineParserPrioritizesM3u8AndRejectsNonHttpSchemes() {
        String playFrom = "fakem3u8$$$bfzym3u8$$$directmp4";
        String playUrl = "第1集$https://web.example.com/play/1.html#恶意$javascript:alert(1)"
                + "$$$第1集$HTTPS://cdn.example.com/ep1/index.m3u8$bfzy#第2集$https://cdn.example.com/ep2/index.m3u8$bfzy"
                + "$$$https://cdn.example.com/movie.mp4";

        List<MacCmsClient.PlayLine> lines = MacCmsClient.parsePlayLines(playFrom, playUrl);
        assertEquals(3, lines.size());
        assertEquals("bfzym3u8", lines.get(0).name());
        assertTrue(lines.get(0).m3u8());
        assertEquals("hls", lines.get(0).episodes().get(0).kind());
        assertEquals("https://cdn.example.com/ep1/index.m3u8", lines.get(0).episodes().get(0).url());
        assertEquals(2, lines.get(0).episodes().size());

        assertEquals("directmp4", lines.get(1).name());
        assertFalse(lines.get(1).m3u8());
        assertEquals("正片", lines.get(1).episodes().get(0).title());
        assertEquals("mp4", lines.get(1).episodes().get(0).kind());

        assertEquals("fakem3u8", lines.get(2).name());
        assertFalse(lines.get(2).m3u8(), "名称含 m3u8 但仅含网页嵌入地址的线路不得误判为 m3u8");
        assertEquals(1, lines.get(2).episodes().size());
        assertEquals("embed", lines.get(2).episodes().get(0).kind());
    }

    @Test
    void macCmsClientBlocksUnsafeRedirectAndOversizedBody() throws Exception {
        AtomicInteger forbiddenHits = new AtomicInteger(0);
        server.createContext("/forbidden", ex -> {
            forbiddenHits.incrementAndGet();
            respondJson(ex, 200, "{\"code\":1,\"list\":[]}");
        });
        server.createContext("/redir-bad", ex -> {
            ex.getResponseHeaders().add("Location", baseUrl + "/forbidden");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.createContext("/huge", ex -> {
            byte[] payload = new byte[2 * 1024 * 1024 + 4096];
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, payload.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(payload);
            }
        });

        // 允许 /redir-bad 与 /huge，拒绝 /forbidden（模拟重定向到私网目标）
        CinemaUriValidator selectiveValidator = new CinemaUriValidator(
                uri -> uri.getPath() == null || !uri.getPath().startsWith("/forbidden"));
        MacCmsClient client = new MacCmsClient(
                httpClients, Duration.ofSeconds(2), mapper, selectiveValidator, null);

        CinemaSource badRedir = dummySource("redir", "BadRedir", baseUrl + "/redir-bad", 10, false, true);
        MacCmsClient.CheckResult redirRes = client.checkSource(badRedir);
        assertFalse(redirRes.ok());
        assertTrue(redirRes.error().contains("公网安全校验"), "错误信息应明确指出安全拦截：" + redirRes.error());
        assertEquals(0, forbiddenHits.get(), "被拦截的重定向目标绝不能被实际访问");

        CinemaSource hugeSrc = dummySource("huge", "HugeSrc", baseUrl + "/huge", 20, false, true);
        MacCmsClient.CheckResult hugeRes = client.checkSource(hugeSrc);
        assertFalse(hugeRes.ok());
        assertTrue(hugeRes.error().contains("2 MiB"));
    }

    @Test
    void aggregationSearchHandlesPartialTimeoutAndRanksRelevanceAndM3u8First() {
        server.createContext("/src-fast", ex -> {
            String query = ex.getRequestURI().getQuery();
            if (query != null && query.contains("ac=list")) {
                respondJson(ex, 200, """
                        {"code":1,"total":10,"class":[{"type_id":1,"type_name":"电影","type_pid":0}]}
                        """);
            } else {
                respondJson(ex, 200, """
                        {"code":1,"page":1,"pagecount":1,"total":1,"list":[{
                          "vod_id":"101","vod_name":"星际穿越","vod_pic":"https://img.example.com/101.jpg",
                          "vod_remarks":"HD中字","vod_year":"2014","vod_area":"美国","type_name":"科幻片",
                          "vod_play_from":"fastm3u8","vod_play_url":"正片$https://cdn.example.com/101.m3u8",
                          "vod_content":"<p>太空史诗</p>"
                        }]}
                        """);
            }
        });
        server.createContext("/src-embed", ex -> respondJson(ex, 200, """
                {"code":1,"list":[{
                  "vod_id":"202","vod_name":"星际穿越 幕后特辑","vod_pic":"",
                  "vod_remarks":"花絮","vod_year":"2014","vod_area":"美国","type_name":"纪录片",
                  "vod_play_from":"web","vod_play_url":"正片$https://web.example.com/202.html"
                }]}
                """));
        server.createContext("/src-hang", ex -> {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            respondJson(ex, 200, "{\"code\":1,\"list\":[]}");
        });

        CinemaUriValidator allowLocal = new CinemaUriValidator(uri -> true);
        ProviderResilienceGuard guard = new ProviderResilienceGuard(null, true, 4, 4, 30, 500);
        MacCmsClient client = new MacCmsClient(httpClients, Duration.ofMillis(350), mapper, allowLocal, guard);

        CinemaSource sFast = dummySource("fast", "极速源", baseUrl + "/src-fast", 20, false, true);
        CinemaSource sEmbed = dummySource("embed", "网页源", baseUrl + "/src-embed", 10, false, true);
        CinemaSource sHang = dummySource("hang", "卡死源", baseUrl + "/src-hang", 5, false, true);
        CinemaSource sDisabled = dummySource("off", "已停用", baseUrl + "/src-fast", 1, false, false);

        CinemaSourceRepository repo = mock(CinemaSourceRepository.class);
        when(repo.findEnabled(false)).thenReturn(List.of(sHang, sEmbed, sFast));
        when(repo.findBySourceKey("off")).thenReturn(Optional.of(sDisabled));
        when(repo.findBySourceKey("fast")).thenReturn(Optional.of(sFast));

        TmdbCinemaService tmdb = mock(TmdbCinemaService.class);
        when(tmdb.isEnabled()).thenReturn(false);

        MangaShelfProperties props = new MangaShelfProperties(
                null, "test", "test", null, null, null, null, null, null,
                new MangaShelfProperties.Cinema("", "", "", 350, 450, 4));
        CinemaAggregationService agg = new CinemaAggregationService(repo, client, tmdb, new CinemaCache(), props);
        try {
            long t0 = System.nanoTime();
            CinemaAggregationService.SearchResponse resp = agg.search("星际穿越", null, false);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            assertTrue(elapsedMs < 1500, "搜索应在总预算内返回而不等待挂起源 3 秒，实际耗时：" + elapsedMs + "ms");
            assertEquals(2, resp.totalHits());
            assertEquals("fast", resp.items().get(0).sourceKey(), "精确匹配 + M3U8 源应排第一");
            assertTrue(resp.items().get(0).hasM3u8());
            assertEquals("embed", resp.items().get(1).sourceKey());

            var hangStatus = resp.sourceStatuses().stream()
                    .filter(st -> "hang".equals(st.sourceKey())).findFirst().orElseThrow();
            assertEquals("TIMEOUT", hangStatus.status());

            // 禁用源详情与分类返回 404
            ApiException offErr = assertThrows(ApiException.class, () -> agg.detail("off", "101", false));
            assertEquals(404, offErr.getStatus());

            // 启用源分类与最新分页正常
            assertEquals(1, agg.categories("fast", false).size());
            assertEquals(1, agg.latest("fast", 1, 1, false).items().size());
        } finally {
            agg.shutdown();
        }
    }

    @Test
    void doubanServiceValidatesPosterWhitelistAndMapsDiscover() {
        server.createContext("/j/search_tags", ex -> respondJson(ex, 200, """
                {"tags":["热门","最新","豆瓣高分"]}
                """));
        server.createContext("/j/search_subjects", ex -> respondJson(ex, 200, """
                {"subjects":[
                  {"id":"123","title":"测试电影","rate":"8.7",
                   "cover":"https://img3.doubanio.com/view/photo/s_ratio_poster/public/p123.jpg",
                   "url":"https://movie.douban.com/subject/123/","episodes_info":"","is_new":true},
                  {"id":"456","title":"非法封面条目","rate":"7.0",
                   "cover":"http://127.0.0.1/evil.jpg",
                   "url":"","episodes_info":"","is_new":false}
                ]}
                """));

        HttpClient rawClient = httpClients.client(Duration.ofSeconds(3), HttpClient.Redirect.NEVER);
        DoubanCinemaClient client = new DoubanCinemaClient(rawClient, mapper, null, baseUrl);
        DoubanCinemaService svc = new DoubanCinemaService(client, mock(CoverCacheService.class), new CinemaUriValidator());

        assertEquals(List.of("热门", "最新", "豆瓣高分"), svc.tags("movie"));
        DoubanCinemaService.DoubanDiscoverPage page = svc.discover("movie", "热门", "recommend", 1, 20);
        assertEquals(2, page.items().size());
        assertTrue(page.items().get(0).coverProxyUrl().startsWith("/api/v1/cinema/douban-poster?url="));
        assertEquals("", page.items().get(1).coverProxyUrl(), "非豆瓣白名单封面不得生成代理链接");

        // 严格拒绝非白名单海报地址
        for (String bad : List.of(
                "http://img3.doubanio.com/view/photo/s_ratio_poster/public/p1.jpg",
                "https://evil.com/view/photo/p1.jpg",
                "https://img3.doubanio.com/view/photo/../../etc/passwd.jpg",
                "https://127.0.0.1/view/photo/p1.jpg")) {
            ApiException err = assertThrows(ApiException.class, () -> svc.fetchPoster(bad),
                    "应当拒绝非法豆瓣海报：" + bad);
            assertEquals(400, err.getStatus());
        }
    }

    @Test
    void tmdbServiceHandlesUnconfigured503ConfiguredDiscoverAndZeroSecretLeak() {
        String secretV3Key = "super-secret-tmdb-v3-key-999";
        server.createContext("/3/genre/movie/list", ex -> {
            assertTrue(ex.getRequestURI().getQuery().contains("api_key=" + secretV3Key));
            respondJson(ex, 200, """
                    {"genres":[{"id":878,"name":"科幻"},{"id":18,"name":"剧情"}]}
                    """);
        });
        server.createContext("/3/discover/movie", ex -> {
            assertTrue(ex.getRequestURI().getQuery().contains("with_genres=878"));
            assertTrue(ex.getRequestURI().getQuery().contains("primary_release_year=2025"));
            respondJson(ex, 200, """
                    {"page":1,"total_pages":5,"total_results":100,"results":[
                      {"id":9001,"title":"测试科幻片","original_title":"Sci-Fi Test",
                       "overview":"简介","release_date":"2025-05-01","vote_average":8.35,
                       "poster_path":"/abc123_Poster.jpg","genre_ids":[878],"backdrop_path":" /scene-1.webp "},
                      {"id":9002,"title":"无剧照"},
                      {"id":9003,"title":"非法剧照","backdrop_path":"/sub/scene.jpg"}
                    ]}
                    """);
        });
        server.createContext("/3/trending/tv/week", ex -> respondJson(ex, 500, "{\"status_message\":\"err\"}"));

        HttpClient rawClient = httpClients.client(Duration.ofSeconds(3), HttpClient.Redirect.NEVER);

        // 1) 未配置 Key -> 显式 503 TMDB_NOT_CONFIGURED
        TmdbCinemaClient disabledClient = new TmdbCinemaClient(
                rawClient, mapper, null, "", baseUrl + "/3", baseUrl + "/img");
        TmdbCinemaService disabledSvc = new TmdbCinemaService(
                disabledClient, mock(CoverCacheService.class), new CinemaUriValidator());
        assertFalse(disabledSvc.isEnabled());
        ApiException uncfg = assertThrows(ApiException.class,
                () -> disabledSvc.discover("movie", "trending", null, null, "popularity", 1));
        assertEquals(503, uncfg.getStatus());
        assertEquals("TMDB_NOT_CONFIGURED", uncfg.getCode());

        // 2) 非法 TMDB 海报路径严格返回 400
        for (String badPath : List.of("../etc/passwd.jpg", "/sub/dir/a.jpg", "https://evil.com/a.jpg", "/a.svg")) {
            ApiException err = assertThrows(ApiException.class, () -> disabledSvc.fetchPoster(badPath),
                    "应当拦截非法 TMDB 海报路径：" + badPath);
            assertEquals(400, err.getStatus());
        }

        // 2b) 代理模式下跳过本地 fake-ip DNS 校验，海报正常回源不误杀
        server.createContext("/img/w500/proxy_ok.jpg", ex -> {
            byte[] img = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00};
            ex.getResponseHeaders().add("Content-Type", "image/jpeg");
            ex.sendResponseHeaders(200, img.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(img);
            }
        });
        CoverCacheService passthroughCache = mock(CoverCacheService.class);
        when(passthroughCache.getOrFetch(org.mockito.ArgumentMatchers.eq("tmdb"),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    var supplier = (java.util.function.Supplier<CoverCacheService.CoverData>) inv.getArgument(2);
                    return supplier.get();
                });
        TmdbCinemaClient proxyClient = new TmdbCinemaClient(
                rawClient, mapper, null, secretV3Key, baseUrl + "/3", baseUrl + "/img", true);
        TmdbCinemaService proxySvc = new TmdbCinemaService(
                proxyClient, passthroughCache, new CinemaUriValidator(u -> false));
        CoverCacheService.CoverData posterData = proxySvc.fetchPoster("/proxy_ok.jpg");
        assertNotNull(posterData);
        assertEquals("image/jpeg", posterData.contentType());

        // 3) 配置 Key 后正常发现，且 500 错误消息绝不泄露密钥
        TmdbCinemaClient enabledClient = new TmdbCinemaClient(
                rawClient, mapper, null, secretV3Key, baseUrl + "/3", baseUrl + "/img");
        TmdbCinemaService enabledSvc = new TmdbCinemaService(
                enabledClient, mock(CoverCacheService.class), new CinemaUriValidator());
        assertTrue(enabledSvc.isEnabled());
        assertEquals(2, enabledSvc.genres("movie").size());

        TmdbCinemaService.TmdbDiscoverPage page = enabledSvc.discover("movie", "discover", 878, 2025, "rating", 1);
        assertEquals(3, page.items().size());
        assertEquals("2025", page.items().get(0).year());
        assertEquals("8.4", page.items().get(0).rate());
        assertEquals("/api/v1/cinema/tmdb-poster?path=%2Fabc123_Poster.jpg", page.items().get(0).coverProxyUrl());

        assertEquals("/api/v1/cinema/tmdb-poster?path=%2Fscene-1.webp&size=w1280",
                page.items().getFirst().backdropProxyUrl());
        assertEquals("", page.items().get(1).backdropProxyUrl());
        assertEquals("", page.items().get(2).backdropProxyUrl());

        ApiException upstreamErr = assertThrows(ApiException.class,
                () -> enabledSvc.discover("tv", "trending", null, null, "popularity", 1));
        assertEquals(503, upstreamErr.getStatus());
        assertFalse(upstreamErr.getMessage().contains(secretV3Key), "错误信息绝不得泄露 TMDB API Key");
    }

    @Test
    void tmdbDetailParsesCreditsRecommendationsAndCachesByTypeAndId() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/3/", ex -> {
            requests.incrementAndGet();
            if (!ex.getRequestURI().getQuery().equals("language=zh-CN&append_to_response=credits,recommendations,similar")) {
                respondJson(ex, 400, "{}");
                return;
            }
            switch (ex.getRequestURI().getPath()) {
                case "/3/movie/7" -> respondJson(ex, 200, """
                        {"id":7,"title":"电影","original_title":"Movie","overview":"简介","tagline":"标语",
                         "vote_average":8.39,"vote_count":123,"release_date":"2025-01-02","runtime":105,
                         "status":"Released","production_countries":[{"name":"中国"}],"genres":[{"id":18,"name":"剧情"}],
                         "poster_path":"/m.jpg","backdrop_path":"/b.webp",
                         "credits":{"crew":[{"job":"Writer","name":"甲"},{"job":"Director","name":"乙"},
                                            {"job":"Director","name":"乙"}],
                                    "cast":[{"name":"丙"},{"name":"丙 "},{"name":"丁"}]},
                         "recommendations":{"results":[{"id":0},{"id":7,"title":"自身过滤"},{"id":8,"title":"推荐","genre_ids":[18],
                              "poster_path":"/r.jpg","backdrop_path":"/s.png"},
                              {"id":9,"original_title":"Original","poster_path":"../bad.jpg","backdrop_path":"/a/b.jpg"},
                              {"id":10,"title":"A"},{"id":11,"title":"B"},{"id":12,"title":"C"},
                              {"id":13,"title":"D"},{"id":14,"title":"E"},{"id":15,"title":"F"}]},
                         "similar":{"results":[{"id":8,"title":"重复过滤"},{"id":16,"title":"G"},
                              {"id":17,"title":"H"},{"id":18,"title":"I"},{"id":19,"title":"J"},
                              {"id":20,"title":"K"},{"id":21,"title":"L"},{"id":22,"title":"M"}]}}
                        """);
                case "/3/tv/7" -> respondJson(ex, 200, """
                        {"id":7,"name":"剧集","original_name":"Series","first_air_date":"2024-03-04",
                         "number_of_seasons":2,"number_of_episodes":24,"episode_run_time":[0,45,60],
                         "last_episode_to_air":{"runtime":55},"status":"Returning Series","origin_country":["CN"],
                         "created_by":[{"name":"主创"}],"credits":{"crew":[{"name":"导演","job":"Director"}]},
                         "recommendations":{"results":[{"id":10,"name":"推荐剧集"}]}}
                        """);
                case "/3/tv/8" -> respondJson(ex, 200, """
                        {"id":8,"original_name":"Original","episode_run_time":[],"last_episode_to_air":{"runtime":55},
                         "credits":{"crew":[{"name":"甲","job":"Executive Producer"},{"name":"乙","job":"Director"}]}}
                        """);
                default -> respondJson(ex, 404, "{}");
            }
        });
        var guard = new ProviderResilienceGuard(null, true, 1, 1, 30, 100);
        var service = detailService("fixture.token", guard);
        var mvc = MockMvcBuilders.standaloneSetup(new CinemaController(null, null, service, null))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/api/v1/cinema/tmdb/movie/404"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TMDB_NOT_FOUND"));
        assertEquals(ProviderResilienceGuard.CircuitState.CLOSED, guard.circuitState("tmdb"));
        mvc.perform(get("/api/v1/cinema/tmdb/movie/7"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.tmdbId").value(7))
                .andExpect(jsonPath("$.title").value("电影")).andExpect(jsonPath("$.rate").value("8.4"))
                .andExpect(jsonPath("$.voteCount").value(123)).andExpect(jsonPath("$.year").value("2025"))
                .andExpect(jsonPath("$.genres[0].name").value("剧情"));
        var movie = service.detail("movie", 7);
        assertEquals(105, movie.runtimeMinutes());
        assertEquals("已上映", movie.status());
        assertEquals(List.of("中国"), movie.countries());
        assertEquals(List.of("乙"), movie.directors());
        assertEquals(List.of("丙", "丁"), movie.cast());
        String proxy = "/api/v1/cinema/tmdb-poster?path=%2F";
        assertEquals(proxy + "m.jpg", movie.coverProxyUrl());
        assertEquals(proxy + "b.webp&size=w1280", movie.backdropProxyUrl());
        assertEquals(14, movie.recommendations().size());
        assertEquals(proxy + "r.jpg", movie.recommendations().getFirst().coverProxyUrl());
        assertEquals(proxy + "s.png&size=w1280", movie.recommendations().getFirst().backdropProxyUrl());
        assertEquals("", movie.recommendations().get(1).coverProxyUrl());
        assertEquals("", movie.recommendations().get(1).backdropProxyUrl());
        var tv = service.detail("tv", 7);
        assertSame(tv, service.detail("tv", 7));
        assertEquals("剧集", tv.title());
        assertEquals("2024-03-04", tv.releaseDate());
        assertEquals("连载中", tv.status());
        assertEquals(45, tv.runtimeMinutes());
        assertEquals(2, tv.seasonCount());
        assertEquals(24, tv.episodeCount());
        assertEquals(List.of("CN"), tv.countries());
        assertEquals(List.of("主创"), tv.directors());
        assertEquals("推荐剧集", tv.recommendations().getFirst().title());
        var fallback = service.detail("tv", 8);
        assertEquals("Original", fallback.title());
        assertEquals(55, fallback.runtimeMinutes());
        assertEquals(List.of("甲", "乙"), fallback.directors());
        assertEquals(4, requests.get());
    }

    @Test
    void tmdbDetailRejectsInvalidParametersBeforeCheckingConfigurationOrCallingUpstream() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/", ex -> {
            requests.incrementAndGet();
            respondJson(ex, 500, "{}");
        });
        for (String key : List.of("", "fixture")) {
            var service = detailService(key, null);
            var mvc = MockMvcBuilders.standaloneSetup(new CinemaController(null, null, service, null))
                    .setControllerAdvice(new GlobalExceptionHandler()).build();
            String path = "/api/v1/cinema/tmdb/";
            mvc.perform(get(path + "anime/7")).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_TYPE"));
            for (String id : List.of("0", "-1", "abc", "1.2", "9999999999999999999999")) {
                mvc.perform(get(path + "movie/" + id)).andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("INVALID_TMDB_ID"));
            }
            if (key.isEmpty()) {
                mvc.perform(get(path + "movie/7")).andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.code").value("TMDB_NOT_CONFIGURED"));
            }
        }
        assertEquals(0, requests.get());
    }

    private TmdbCinemaService detailService(String key, ProviderResilienceGuard guard) {
        var client = new TmdbCinemaClient(httpClients.client(Duration.ofSeconds(3), HttpClient.Redirect.NEVER),
                mapper, guard, key, baseUrl + "/3", baseUrl + "/img");
        return new TmdbCinemaService(client, mock(CoverCacheService.class), new CinemaUriValidator());
    }

    @Test
    void tmdbPosterRouteValidatesSizesAndSeparatesDiskCache(@TempDir Path temp) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/", ex -> {
            requests.incrementAndGet();
            byte[] body = ex.getRequestURI().getPath().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "image/jpeg");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        var props = mock(MangaShelfProperties.class);
        when(props.processing()).thenReturn(new MangaShelfProperties.Processing(
                "", "", temp.resolve("work").toString(), 0, 0, 0, 0));
        var client = new TmdbCinemaClient(httpClients.client(Duration.ofSeconds(3), HttpClient.Redirect.NEVER),
                mapper, null, "", baseUrl + "/3", baseUrl + "/img/w500/", true);
        assertEquals(URI.create(baseUrl + "/img/w500/a.jpg"), client.resolvePosterUri("/a.jpg"));
        var service = new TmdbCinemaService(client, new CoverCacheService(props, null, httpClients, null),
                new CinemaUriValidator());
        var mvc = MockMvcBuilders.standaloneSetup(new CinemaController(null, null, service, null))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String route = "/api/v1/cinema/tmdb-poster";
        for (String invalid : List.of("original", "../w500", "w780")) {
            assertThrows(ApiException.class, () -> client.resolvePosterUri("/a.jpg", invalid));
            mvc.perform(get(route).param("path", "/a.jpg").param("size", invalid))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_IMAGE_SIZE"));
        }
        assertEquals(0, requests.get());
        mvc.perform(get(route).param("path", "/a.jpg"))
                .andExpect(status().isOk()).andExpect(content().string("/img/w500/a.jpg"));
        var response = mvc.perform(get(route).param("path", "/a.jpg").param("size", "w1280"))
                .andExpect(status().isOk()).andExpect(content().string("/img/w1280/a.jpg"))
                .andExpect(header().exists("ETag")).andReturn().getResponse();
        mvc.perform(get(route).param("path", "/a.jpg").param("size", "w500"))
                .andExpect(status().isOk()).andExpect(content().string("/img/w500/a.jpg"));
        mvc.perform(get(route).param("path", "/a.jpg").param("size", "w1280")
                        .header("If-None-Match", response.getHeader("ETag")))
                .andExpect(status().isNotModified());
        var reopened = new TmdbCinemaService(client, new CoverCacheService(props, null, httpClients, null),
                new CinemaUriValidator());
        assertArrayEquals("/img/w500/a.jpg".getBytes(StandardCharsets.UTF_8), reopened.fetchPoster("/a.jpg").bytes());
        assertArrayEquals("/img/w1280/a.jpg".getBytes(StandardCharsets.UTF_8),
                reopened.fetchPoster("/a.jpg", " W1280 ").bytes());
        assertEquals(2, requests.get());
    }

    private static final String STREAM = "/api/v1/cinema/search/stream";

    private static CinemaSource checkedSource(String key, int priority, String status, Integer latency) {
        return new CinemaSource(UUID.randomUUID(), key, key, "", "", false, true, priority,
                null, status, latency, "", Instant.now(), Instant.now());
    }

    private CinemaAggregationService aggregation(List<CinemaSource> sources, MacCmsClient client,
                                                 CinemaCache cache, int budget, int concurrency) {
        var repo = mock(CinemaSourceRepository.class);
        when(repo.findEnabled(false)).thenReturn(sources);
        var props = new MangaShelfProperties(null, "test", "test", null, null, null, null, null, null,
                new MangaShelfProperties.Cinema("", "", "", budget, budget, concurrency));
        return new CinemaAggregationService(repo, client, null, cache, props);
    }

    private static MockMvc cinemaMvc(CinemaAggregationService aggregation) {
        return MockMvcBuilders.standaloneSetup(new CinemaController(aggregation, null, null, null))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void partialFailureKeepsSuccessfulSourcesAcrossSearchAndStreamUntilInvalidated() throws Exception {
        var requests = new AtomicInteger();
        var failures = new AtomicInteger();
        server.createContext("/ok", ex -> {
            requests.incrementAndGet();
            respondJson(ex, 200, """
                    {"code":1,"list":[{"vod_id":"1","vod_name":"ABC"}]}
                    """);
        });
        server.createContext("/bad", ex -> {
            failures.incrementAndGet();
            respondJson(ex, 503, "{}");
        });
        var client = new MacCmsClient(httpClients, Duration.ofSeconds(2), mapper, new CinemaUriValidator(uri -> true), null);
        var cache = new CinemaCache();
        var agg = aggregation(List.of(dummySource("bad", "异常", baseUrl + "/bad", 1, false, true),
                dummySource("ok", "正常", baseUrl + "/ok", 2, false, true)), client, cache, 3000, 1);
        try {
            assertEquals(1, agg.search(" ABC ", null, false).totalHits());
            assertEquals(1, agg.search("abc", null, false).totalHits());
            assertEquals(2, failures.get());
            var result = cinemaMvc(agg).perform(get(STREAM).param("q", "AbC")).andReturn();
            result.getAsyncResult(4000);
            String body = result.getResponse().getContentAsString();
            assertEquals(List.of("ok", "bad"), body.lines().filter(line -> line.startsWith("data:"))
                    .map(line -> mapper.readTree(line.substring(5))).filter(event -> event.has("status"))
                    .map(event -> event.path("status").path("sourceKey").asString()).toList());
            assertEquals(1, requests.get());
            assertEquals(3, failures.get());

            long generation = cache.currentGeneration();
            var old = cache.sourceSearch.get("ok|abc");
            assertNotNull(old);
            cache.invalidateAllMacCms();
            cache.putIfCurrent(cache.sourceSearch, "ok|abc", old, CinemaCache.SOURCE_SEARCH_TTL_MS, generation);
            assertNull(cache.sourceSearch.get("ok|abc"));
            assertEquals(1, agg.search("ABC", "ok", false).totalHits());
            assertEquals(2, requests.get());
        } finally {
            agg.shutdown();
        }
    }

    @Test
    void searchSchedulesHealthySourcesByPriorityThenKnownLatencyStably() throws Exception {
        var cfg = MangaShelfProperties.Cinema.defaults();
        assertEquals(24, cfg.effectiveMaxConcurrency());
        assertEquals(3500, cfg.effectiveSourceTimeoutMs());
        assertEquals(6000, cfg.effectiveSearchTimeoutMs());
        assertEquals(32, new MangaShelfProperties.Cinema("", "", "", 0, 0, 100).effectiveMaxConcurrency());
        var order = new ArrayList<String>();
        var client = mock(MacCmsClient.class);
        when(client.search(any(), any(), any())).thenAnswer(invocation -> {
            order.add(invocation.getArgument(0, CinemaSource.class).sourceKey());
            return List.of();
        });
        var agg = aggregation(List.of(checkedSource("failed", 1, "FAILED", 1), checkedSource("slow", 2, "OK", 90),
                checkedSource("unknown", 2, "UNKNOWN", null), checkedSource("fast", 2, "OK", 3),
                checkedSource("first", 1, "OK", 200), checkedSource("tie", 2, "OK", 3)),
                client, new CinemaCache(), 3000, 1);
        try {
            agg.search("示例", null, false);
            assertEquals(List.of("first", "fast", "tie", "slow", "unknown", "failed"), order);
        } finally {
            agg.shutdown();
        }
    }

    @Test
    void streamValidatesSynchronouslyAndEmitsFastSourceBeforeSlowSourceIsReleased() throws Exception {
        var slow = checkedSource("slow", 1, "OK", 5);
        var fast = checkedSource("fast", 2, "OK", 10);
        var release = new CountDownLatch(1);
        var client = mock(MacCmsClient.class);
        when(client.search(eq(slow), any(), any())).thenAnswer(invocation -> {
            release.await();
            return List.of();
        });
        when(client.search(eq(fast), any(), any())).thenReturn(List.of(
                new MacCmsClient.VodSummary("fast", "快", "1", "影片", "", "", "", "", "", "", 1, true)));
        var cache = new CinemaCache();
        var agg = aggregation(List.of(slow, fast), client, cache, 5000, 2);
        try {
            var mvc = cinemaMvc(agg);
            for (String invalid : List.of(" ", "a".repeat(101))) {
                assertEquals(400, assertThrows(ApiException.class, () -> agg.searchStream(invalid, null, false)).getStatus());
                mvc.perform(get(STREAM).param("q", invalid).accept(MediaType.TEXT_EVENT_STREAM))
                        .andExpect(request().asyncNotStarted()).andExpect(status().isBadRequest())
                        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                        .andExpect(jsonPath("$.code").value(invalid.isBlank() ? "EMPTY_QUERY" : "QUERY_TOO_LONG"));
            }
            var result = mvc.perform(get(STREAM).param("q", "影片").accept(MediaType.TEXT_EVENT_STREAM))
                    .andExpect(request().asyncStarted()).andExpect(header().string("Cache-Control", "no-cache"))
                    .andExpect(header().string("X-Accel-Buffering", "no"))
                    .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)).andReturn();
            await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
                String partial = result.getResponse().getContentAsString();
                assertTrue(partial.startsWith("event:start"), partial);
                assertTrue(partial.contains("event:source") && partial.contains("\"sourceKey\":\"fast\""), partial);
                assertFalse(partial.contains("event:done"));
            });
            assertNotNull(cache.sourceSearch.get("fast|影片"));
            cache.invalidateAllMacCms();
            release.countDown();
            result.getAsyncResult(4000);
            assertNull(cache.sourceSearch.get("slow|影片"), "变更前在途搜索不能回填旧结果");
            String body = result.getResponse().getContentAsString();
            assertEquals(List.of("event:start", "event:source", "event:source", "event:done"),
                    body.lines().filter(line -> line.startsWith("event:")).toList());
            var events = body.lines().filter(line -> line.startsWith("data:"))
                    .map(line -> mapper.readTree(line.substring(5))).toList();
            assertEquals("影片", events.get(0).path("query").asString());
            assertEquals(2, events.get(0).path("totalSources").asInt());
            assertEquals(2, events.get(1).path("sourcePriority").asInt());
            assertEquals(3, events.get(1).path("items").get(0).path("matchScore").asInt());
            assertEquals("slow", events.get(2).path("status").path("sourceKey").asString());
            assertEquals(2, events.get(3).path("completedSources").asInt());
            assertEquals(1, events.get(3).path("totalHits").asInt());
        } finally {
            release.countDown();
            agg.shutdown();
        }
    }

    @Test
    void streamCancelsRunningSourcesOnDisconnectAndReportsTimeoutForQueuedSourcesAtDeadline() throws Exception {
        for (boolean disconnect : List.of(true, false)) {
            var entered = new CountDownLatch(1);
            var interrupted = new CountDownLatch(1);
            var client = mock(MacCmsClient.class);
            when(client.search(any(), any(), any())).thenAnswer(invocation -> {
                entered.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    throw e;
                }
                return List.of();
            });
            var agg = aggregation(List.of(checkedSource("first", 1, "OK", 1), checkedSource("queued", 2, "OK", 1)),
                    client, new CinemaCache(), disconnect ? 8000 : 500, 1);
            try {
                var result = cinemaMvc(agg).perform(get(STREAM).param("q", "示例")).andReturn();
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                if (disconnect) {
                    var context = (MockAsyncContext) result.getRequest().getAsyncContext();
                    for (var listener : context.getListeners()) {
                        listener.onError(new AsyncEvent(context, new IOException("客户端断开")));
                    }
                } else {
                    result.getAsyncResult(3000);
                    String body = result.getResponse().getContentAsString();
                    assertEquals(2, body.lines().filter(line -> line.contains("\"TIMEOUT\"")).count(), body);
                    assertTrue(body.contains("event:done") && body.contains("\"completedSources\":2"), body);
                }
                assertTrue(interrupted.await(2, TimeUnit.SECONDS), "在途回源任务应被中断");
            } finally {
                agg.shutdown();
            }
        }
    }

    private static CinemaSource dummySource(String key, String name, String apiUrl,
                                            int priority, boolean adult, boolean enabled) {
        Instant now = Instant.now();
        return new CinemaSource(UUID.randomUUID(), key, name, apiUrl, "", adult, enabled,
                priority, null, "UNKNOWN", null, "", now, now);
    }

    private static void respondJson(com.sun.net.httpserver.HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
