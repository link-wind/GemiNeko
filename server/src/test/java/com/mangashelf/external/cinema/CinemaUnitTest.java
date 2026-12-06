package com.mangashelf.external.cinema;

import com.mangashelf.config.ApiException;
import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.MangaShelfProperties;
import com.mangashelf.config.ProviderResilienceGuard;
import com.mangashelf.external.provider.CoverCacheService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
                       "poster_path":"/abc123_Poster.jpg","genre_ids":[878]}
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
        server.createContext("/img/proxy_ok.jpg", ex -> {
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
        assertEquals(1, page.items().size());
        assertEquals("2025", page.items().get(0).year());
        assertEquals("8.4", page.items().get(0).rate());
        assertEquals("/api/v1/cinema/tmdb-poster?path=%2Fabc123_Poster.jpg", page.items().get(0).coverProxyUrl());

        ApiException upstreamErr = assertThrows(ApiException.class,
                () -> enabledSvc.discover("tv", "trending", null, null, "popularity", 1));
        assertEquals(503, upstreamErr.getStatus());
        assertFalse(upstreamErr.getMessage().contains(secretV3Key), "错误信息绝不得泄露 TMDB API Key");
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
