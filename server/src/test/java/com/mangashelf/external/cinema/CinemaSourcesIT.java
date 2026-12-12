package com.mangashelf.external.cinema;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 影视专区 Phase 1 真实 PostgreSQL 18（Flyway V43）与 Spring Security 端到端集成测试：
 * 1) 验证 V43 cinema_sources 表结构与数据库级 CHECK 约束；
 * 2) 验证访客（免登录 200 / 管理端 401）、普通用户（管理端 403）、管理员（完整 CRUD / MoonTV 导入导出）真实鉴权链路；
 * 3) 验证 MoonTV 批量导入对私网 SSRF 地址的拦截、merge/replace 模式保护及公开接口对成人源/禁用源的过滤。
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.flyway.enabled=true",
                "mangashelf.admin-password=cinema-admin-pass",
                "mangashelf.embedding.enabled=false",
                "mangashelf.bangumi.enabled=false",
                "mangashelf.redis.enabled=false",
                "mangashelf.hotspot-cache.broadcast-enabled=false",
                "mangashelf.cinema.tmdb-api-key=",
                "mangashelf.jobs.dispatch-interval-ms=600000",
                "mangashelf.jobs.recovery-interval-ms=600000",
                "spring.rabbitmq.listener.simple.auto-startup=false"
        }
)
@ActiveProfiles("api")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class CinemaSourcesIT {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("mangashelf_cinema_it")
            .withUsername("mangashelf")
            .withPassword("mangashelf");

    static {
        POSTGRES.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                POSTGRES.stop();
            } catch (Exception ignored) {
            }
        }));
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper mapper;

    private String baseUrl;

    @BeforeEach
    void resetTable() {
        baseUrl = "http://127.0.0.1:" + port;
        jdbc.update("DELETE FROM cinema_sources");
    }

    @Test
    void flywayV43DatabaseCheckConstraintsEnforceIntegrity() {
        // 非法 source_key（含大写与空格）被 DB CHECK 拦截
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO cinema_sources (id, source_key, name, api_url)
                VALUES (?, 'Bad Key', '非法', 'https://93.184.216.34/api')
                """, UUID.randomUUID()));

        // 非法协议被 DB CHECK 拦截
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO cinema_sources (id, source_key, name, api_url)
                VALUES (?, 'ftp_bad', '非法协议', 'ftp://93.184.216.34/api')
                """, UUID.randomUUID()));

        // 非法测活状态枚举被 DB CHECK 拦截
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO cinema_sources (id, source_key, name, api_url, last_status)
                VALUES (?, 'status_bad', '非法状态', 'https://93.184.216.34/api', 'BROKEN')
                """, UUID.randomUUID()));

        // 负延迟被 DB CHECK 拦截
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO cinema_sources (id, source_key, name, api_url, last_latency_ms)
                VALUES (?, 'neg_latency', '负延迟', 'https://93.184.216.34/api', -1)
                """, UUID.randomUUID()));
    }

    @Test
    void guestStreamFiltersBeforeCacheLookupAndRejectsMissingQueryAsJson(@Autowired CinemaCache cache) throws Exception {
        for (String key : List.of("visible", "adult", "disabled")) {
            jdbc.update("""
                    INSERT INTO cinema_sources (id, source_key, name, api_url, is_adult, enabled)
                    VALUES (?, ?, ?, 'https://example.invalid/api', ?, ?)
                    """, UUID.randomUUID(), key, key, key.equals("adult"), !key.equals("disabled"));
            cache.putIfCurrent(cache.sourceSearch, key + "|test", new CinemaCache.SingleSourceCacheEntry(List.of(), 7),
                    CinemaCache.SOURCE_SEARCH_TTL_MS, cache.currentGeneration());
        }
        String route = baseUrl + "/api/v1/cinema/search/stream";
        try (HttpClient guest = HttpClient.newHttpClient()) {
            var invalid = guest.send(HttpRequest.newBuilder(URI.create(route)).header("Accept", "text/event-stream")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, invalid.statusCode(), invalid.body());
            assertEquals("EMPTY_QUERY", mapper.readTree(invalid.body()).path("code").asString());
            for (String params : List.of("", "&sources=adult,disabled&includeAdult=true", "&sources=disabled")) {
                var request = HttpRequest.newBuilder(URI.create(route + "?q=test" + params))
                        .header("Accept", "text/event-stream").GET().build();
                var response = guest.send(request, HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
                var events = response.body().lines().filter(line -> line.startsWith("data:"))
                        .map(line -> mapper.readTree(line.substring(5))).toList();
                int expected = params.equals("&sources=disabled") ? 0 : 1;
                assertEquals(expected + 2, events.size(), response.body());
                assertEquals(expected, events.getFirst().path("totalSources").asInt());
                assertEquals(expected, events.getLast().path("completedSources").asInt());
                if (expected > 0) {
                    var status = events.get(1).path("status");
                    assertEquals(params.isEmpty() ? "visible" : "adult", status.path("sourceKey").asString());
                    assertEquals("OK", status.path("status").asString());
                }
            }
        } finally {
            cache.invalidateAllMacCms();
        }
    }

    @Test
    void endToEndSecurityBoundaryMoonTvImportExportAndPublicFiltering() throws Exception {
        // 1. 访客免登录读取公开能力与片源列表 -> 200；TMDB 未配 Key -> 503；非法海报 -> 400；管理端 -> 401
        HttpClient guestClient = newSessionClient(new CookieManager());
        HttpResponse<String> capsResp = get(guestClient, "/api/v1/cinema/capabilities");
        assertEquals(200, capsResp.statusCode());
        JsonNode caps = mapper.readTree(capsResp.body());
        assertTrue(caps.path("doubanEnabled").asBoolean());
        assertFalse(caps.path("tmdbEnabled").asBoolean());
        assertEquals(0, caps.path("enabledSourceCount").asInt());

        HttpResponse<String> tmdbResp = get(guestClient, "/api/v1/cinema/tmdb/discover?type=movie");
        assertEquals(503, tmdbResp.statusCode());
        assertEquals("TMDB_NOT_CONFIGURED", mapper.readTree(tmdbResp.body()).path("code").asText());

        assertEquals(400, get(guestClient, "/api/v1/cinema/douban-poster?url=http://127.0.0.1/a.jpg").statusCode());
        assertEquals(400, get(guestClient, "/api/v1/cinema/tmdb-poster?path=../secret.jpg").statusCode());

        HttpResponse<String> guestAdminResp = get(guestClient, "/api/v1/admin/cinema/sources");
        assertEquals(401, guestAdminResp.statusCode());
        // 未登录访客不带 CSRF 直接写管理端端点也 MUST 返回 401 UNAUTHENTICATED（而非 403）
        HttpResponse<String> guestPostAdmin = postJson(guestClient, new CookieManager(),
                "/api/v1/admin/cinema/sources/import-moontv", "{\"api_site\":{}}");
        assertEquals(401, guestPostAdmin.statusCode(), guestPostAdmin.body());
        HttpResponse<String> guestDelAdmin = delete(guestClient, new CookieManager(),
                "/api/v1/admin/cinema/sources/" + UUID.randomUUID());
        assertEquals(401, guestDelAdmin.statusCode(), guestDelAdmin.body());

        // 2. 普通注册用户访问管理端 -> 403 FORBIDDEN
        CookieManager userCookies = new CookieManager();
        HttpClient userClient = newSessionClient(userCookies);
        get(userClient, "/api/v1/auth/config");
        HttpResponse<String> regResp = postJson(userClient, userCookies, "/api/v1/auth/register",
                "{\"login\":\"cinema_reader_1\",\"password\":\"reader-pass-123\"}");
        assertEquals(201, regResp.statusCode(), regResp.body());
        HttpResponse<String> userLoginResp = postJson(userClient, userCookies, "/api/v1/auth/login",
                "{\"login\":\"cinema_reader_1\",\"password\":\"reader-pass-123\"}");
        assertEquals(200, userLoginResp.statusCode(), userLoginResp.body());
        HttpResponse<String> userAdminResp = get(userClient, "/api/v1/admin/cinema/sources");
        assertEquals(403, userAdminResp.statusCode(), userAdminResp.body());

        // 3. 管理员登录：MoonTV config.json 批量导入（含合法公网源、成人源与 SSRF 拦截源）
        CookieManager adminCookies = new CookieManager();
        HttpClient adminClient = newSessionClient(adminCookies);
        get(adminClient, "/api/v1/auth/config");
        HttpResponse<String> loginResp = postJson(adminClient, adminCookies, "/api/v1/auth/login",
                "{\"login\":\"admin\",\"password\":\"cinema-admin-pass\"}");
        assertEquals(200, loginResp.statusCode(), loginResp.body());
        get(adminClient, "/api/v1/auth/me");

        // 3a. 管理员签发的受限 Bearer API Token 不得越权访问影视片源管理端（DESIGN 17.1）
        HttpResponse<String> tokenResp = postJson(adminClient, adminCookies, "/api/v1/me/api-tokens",
                "{\"name\":\"readonly-probe\",\"scopes\":[\"catalog:read\"]}");
        assertEquals(200, tokenResp.statusCode(), tokenResp.body());
        String rawToken = mapper.readTree(tokenResp.body()).path("rawToken").asText();
        assertFalse(rawToken.isBlank());
        HttpRequest bearerGet = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/admin/cinema/sources"))
                .header("Authorization", "Bearer " + rawToken).GET().build();
        assertEquals(403, guestClient.send(bearerGet, HttpResponse.BodyHandlers.ofString()).statusCode());
        HttpRequest bearerPost = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/admin/cinema/sources/import-moontv"))
                .header("Authorization", "Bearer " + rawToken)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"api_site\":{}}")).build();
        assertEquals(403, guestClient.send(bearerPost, HttpResponse.BodyHandlers.ofString()).statusCode());

        // 3b. 大写 HTTPS:// 协议自动规范化为小写满足 V43 DB CHECK（不触发 500/409）
        HttpResponse<String> upperCreate = postJson(adminClient, adminCookies, "/api/v1/admin/cinema/sources",
                "{\"sourceKey\":\"upper_case_ok\",\"name\":\"大写协议测试\",\"apiUrl\":\"HTTPS://93.184.216.34/api.php/provide/vod\"}");
        assertEquals(201, upperCreate.statusCode(), upperCreate.body());
        assertTrue(mapper.readTree(upperCreate.body()).path("apiUrl").asText().startsWith("https://"));
        assertEquals(204, delete(adminClient, adminCookies,
                "/api/v1/admin/cinema/sources/" + mapper.readTree(upperCreate.body()).path("id").asText()).statusCode());

        String moonTvPayload = """
                {
                  "mode": "merge",
                  "config": {
                    "cache_time": 7200,
                    "api_site": {
                      "pub_alpha": {
                        "name": "公网影视一号",
                        "api": "https://93.184.216.34/api.php/provide/vod",
                        "detail": "https://93.184.216.34",
                        "is_adult": false
                      },
                      "pub_adult": {
                        "name": "受限内容源",
                        "api": "https://1.1.1.1/api.php/provide/vod",
                        "is_adult": true
                      },
                      "evil_local": {
                        "name": "内网探针",
                        "api": "http://127.0.0.1/api.php/provide/vod"
                      },
                      "Bad Key!": {
                        "name": "非法标识",
                        "api": "https://8.8.8.8/api.php/provide/vod"
                      }
                    }
                  }
                }
                """;
        HttpResponse<String> importResp = postJson(adminClient, adminCookies,
                "/api/v1/admin/cinema/sources/import-moontv", moonTvPayload);
        assertEquals(200, importResp.statusCode());
        JsonNode importJson = mapper.readTree(importResp.body());
        assertEquals(2, importJson.path("imported").asInt());
        assertEquals(0, importJson.path("updated").asInt());
        assertEquals(2, importJson.path("rejected").size());

        // 再次导入同一配置应全部幂等跳过
        HttpResponse<String> importAgain = postJson(adminClient, adminCookies,
                "/api/v1/admin/cinema/sources/import-moontv", moonTvPayload);
        assertEquals(200, importAgain.statusCode());
        assertEquals(2, mapper.readTree(importAgain.body()).path("skipped").asInt());

        // 4. 公开片源接口默认过滤成人源，仅返回 pub_alpha；能力声明同步反映 1 个可用非成人源
        HttpResponse<String> publicSourcesResp = get(guestClient, "/api/v1/cinema/sources");
        assertEquals(200, publicSourcesResp.statusCode());
        JsonNode publicItems = mapper.readTree(publicSourcesResp.body()).path("items");
        assertEquals(1, publicItems.size());
        assertEquals("pub_alpha", publicItems.get(0).path("sourceKey").asText());

        JsonNode capsAfter = mapper.readTree(get(guestClient, "/api/v1/cinema/capabilities").body());
        assertEquals(1, capsAfter.path("enabledSourceCount").asInt());
        assertEquals("latest", capsAfter.path("defaultChannel").asText());

        // 5. replace 模式全部条目被拦截时拒绝清空现有源
        String allBadReplace = """
                {
                  "mode": "replace",
                  "config": {
                    "api_site": {
                      "ssrf_only": { "name": "坏源", "api": "http://169.254.169.254/latest" }
                    }
                  }
                }
                """;
        HttpResponse<String> badReplaceResp = postJson(adminClient, adminCookies,
                "/api/v1/admin/cinema/sources/import-moontv", allBadReplace);
        assertEquals(400, badReplaceResp.statusCode());
        // replace 模式空 api_site 亦拒绝清空
        HttpResponse<String> emptyReplaceResp = postJson(adminClient, adminCookies,
                "/api/v1/admin/cinema/sources/import-moontv", "{\"mode\":\"replace\",\"config\":{\"api_site\":{}}}");
        assertEquals(400, emptyReplaceResp.statusCode());
        assertEquals(2, mapper.readTree(get(adminClient, "/api/v1/admin/cinema/sources").body()).path("items").size());

        // 6. 导出 MoonTV JSON 往返一致 + 单条编辑/删除生效
        HttpResponse<String> exportResp = get(adminClient, "/api/v1/admin/cinema/sources/export-moontv");
        assertEquals(200, exportResp.statusCode());
        JsonNode exported = mapper.readTree(exportResp.body()).path("api_site");
        assertTrue(exported.has("pub_alpha"));
        assertTrue(exported.has("pub_adult"));

        String alphaId = mapper.readTree(get(adminClient, "/api/v1/admin/cinema/sources").body())
                .path("items").get(0).path("id").asText();
        HttpResponse<String> delResp = delete(adminClient, adminCookies, "/api/v1/admin/cinema/sources/" + alphaId);
        assertEquals(204, delResp.statusCode());
    }

    private HttpClient newSessionClient(CookieManager cm) {
        return HttpClient.newBuilder().cookieHandler(cm).build();
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient client, CookieManager cm, String path, String json) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        attachCsrf(b, cm);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(HttpClient client, CookieManager cm, String path) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path)).DELETE();
        attachCsrf(b, cm);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void attachCsrf(HttpRequest.Builder builder, CookieManager cm) {
        for (HttpCookie cookie : cm.getCookieStore().getCookies()) {
            if ("XSRF-TOKEN".equals(cookie.getName())) {
                builder.header("X-XSRF-TOKEN", URLDecoder.decode(cookie.getValue(), StandardCharsets.UTF_8));
                return;
            }
        }
    }
}
