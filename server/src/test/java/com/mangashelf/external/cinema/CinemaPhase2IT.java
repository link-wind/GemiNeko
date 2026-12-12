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
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 影视专区 Phase 2 真实 PostgreSQL 18（Flyway V44）与 Spring Security 端到端集成测试：
 * 1) 验证 V44 favorites 四选一 CHECK、favorites_cinema_key 部分唯一索引与 cinema_watch_progress 约束；
 * 2) 验证服务端影视收藏、状态切换、不安全 coverUrl 拦截、expectedVersion 409 冲突保护与 /me/history & /me/continue 聚合；
 * 3) 验证管理员远端订阅 / Base58 预检（dryRun）与导入、私网 SSRF 拦截、Bearer Token 403 拦截及 HLS 受签名子清单验签拦截。
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.flyway.enabled=true",
                "mangashelf.admin-password=cinema-p2-admin-pass",
                "mangashelf.embedding.enabled=false",
                "mangashelf.bangumi.enabled=false",
                "mangashelf.redis.enabled=false",
                "mangashelf.hotspot-cache.broadcast-enabled=false",
                "mangashelf.cinema.tmdb-api-key=",
                "mangashelf.cinema.hls-token-secret=test-phase2-hls-signing-secret-32bytes",
                "mangashelf.jobs.dispatch-interval-ms=600000",
                "mangashelf.jobs.recovery-interval-ms=600000",
                "spring.rabbitmq.listener.simple.auto-startup=false"
        }
)
@ActiveProfiles("api")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class CinemaPhase2IT {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("mangashelf_cinema_p2_it")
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
    void resetTables() {
        baseUrl = "http://127.0.0.1:" + port;
        jdbc.update("DELETE FROM cinema_watch_progress");
        jdbc.update("DELETE FROM favorites WHERE cinema_vod_id IS NOT NULL");
        jdbc.update("DELETE FROM cinema_sources");
    }

    @Test
    void flywayV44DatabaseConstraintsEnforceFourWayTargetAndProgressIntegrity() {
        UUID adminId = jdbc.queryForObject("SELECT id FROM users WHERE login = 'admin'", UUID.class);
        assertNotNull(adminId);

        // 0 个目标被 favorites_single_target_chk 拦截
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO favorites (id, user_id) VALUES (?, ?)
                """, UUID.randomUUID(), adminId));

        // 缺少 cinema_source_key 被 favorites_single_target_chk 拦截
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO favorites (id, user_id, cinema_vod_id, cinema_title)
                VALUES (?, ?, 'vod1', '缺片源')
                """, UUID.randomUUID(), adminId));

        // 合法 cinema 收藏写入成功，同用户同目标重复插入触发 favorites_cinema_key 唯一索引冲突
        jdbc.update("""
                INSERT INTO favorites (id, user_id, cinema_source_key, cinema_vod_id, cinema_title)
                VALUES (?, ?, 'demo_src', 'vod100', '测试影片')
                """, UUID.randomUUID(), adminId);
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO favorites (id, user_id, cinema_source_key, cinema_vod_id, cinema_title)
                VALUES (?, ?, 'demo_src', 'vod100', '重复影片')
                """, UUID.randomUUID(), adminId));

        // cinema_watch_progress 约束：ordinal >= 1, position_ms >= 0, version >= 1
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO cinema_watch_progress (user_id, source_key, vod_id, title, ordinal, position_ms, version)
                VALUES (?, 'demo_src', 'vod100', '测试影片', 0, 1000, 1)
                """, adminId));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO cinema_watch_progress (user_id, source_key, vod_id, title, ordinal, position_ms, version)
                VALUES (?, 'demo_src', 'vod100', '测试影片', 1, -10, 1)
                """, adminId));
    }

    @Test
    void cinemaFavoritesProgressHistorySubscriptionAndHlsAuthEndToEnd() throws Exception {
        // 1) 访客边界：受保护进度/收藏/订阅返回 401；HLS 篡改令牌返回 403，未知片源返回 404
        HttpClient guest = newClient();
        assertEquals(401, get(guest, "/api/v1/me/cinema-progress").statusCode());
        assertEquals(401, putJson(guest, "/api/v1/me/cinema-progress", "{\"sourceKey\":\"s\",\"vodId\":\"1\",\"expectedVersion\":0}").statusCode());
        assertEquals(401, putEmpty(guest, "/api/v1/me/favorites/cinema?sourceKey=s&vodId=1").statusCode());
        assertEquals(401, postJson(guest, "/api/v1/admin/cinema/sources/import-subscription", "{\"rawText\":\"abc\",\"mode\":\"merge\"}").statusCode());
        assertEquals(403, get(guest, "/api/v1/cinema/hls/variant?token=tampered.signature").statusCode());
        assertEquals(404, get(guest, "/api/v1/cinema/hls/playlist?sourceKey=nonexistent&vodId=1&line=0&ep=0").statusCode());

        // 2) 注册并登录普通用户，验证收藏、进度乐观锁 409、个人历史/续播聚合，以及管理端订阅 403
        String userLogin = "cinema_p2_user_" + UUID.randomUUID().toString().substring(0, 8);
        HttpClient user = newClient();
        assertEquals(201, postJson(user, "/api/v1/auth/register",
                "{\"login\":\"" + userLogin + "\",\"password\":\"user-pass-123\"}").statusCode());
        assertEquals(200, postJson(user, "/api/v1/auth/login",
                "{\"login\":\"" + userLogin + "\",\"password\":\"user-pass-123\"}").statusCode());

        // 普通用户无权调用远端订阅导入
        assertEquals(403, postJson(user, "/api/v1/admin/cinema/sources/import-subscription",
                "{\"rawText\":\"abc\",\"mode\":\"merge\",\"dryRun\":true}").statusCode());

        // 不安全 coverUrl 被 400 拦截
        String badCover = URLEncoder.encode("javascript:alert(1)", StandardCharsets.UTF_8);
        assertEquals(400, putEmpty(user,
                "/api/v1/me/favorites/cinema?sourceKey=demo_src&vodId=9001&title=XSS&coverUrl=" + badCover).statusCode());

        // 合法收藏 + 筛选 + 标记已看完
        assertEquals(204, putEmpty(user,
                "/api/v1/me/favorites/cinema?sourceKey=demo_src&vodId=9001&title="
                        + URLEncoder.encode("星际穿越", StandardCharsets.UTF_8)
                        + "&coverUrl=" + URLEncoder.encode("/api/v1/cinema/douban-poster?url=x", StandardCharsets.UTF_8)).statusCode());
        HttpResponse<String> favResp = get(user, "/api/v1/me/favorites?type=cinema");
        assertEquals(200, favResp.statusCode());
        JsonNode favList = mapper.readTree(favResp.body());
        assertEquals(1, favList.size());
        assertEquals("cinema", favList.get(0).path("type").asText());
        assertEquals("demo_src", favList.get(0).path("cinemaSourceKey").asText());
        assertEquals("9001", favList.get(0).path("cinemaVodId").asText());
        assertEquals("WATCHING", favList.get(0).path("status").asText());

        HttpResponse<String> statusResp = putEmpty(user,
                "/api/v1/me/favorites/cinema/status?sourceKey=demo_src&vodId=9001&status=COMPLETED");
        assertEquals(200, statusResp.statusCode());
        assertEquals("COMPLETED", mapper.readTree(statusResp.body()).path("status").asText());

        // 首次查询单条进度返回 204
        assertEquals(204, get(user, "/api/v1/me/cinema-progress/item?sourceKey=demo_src&vodId=9001").statusCode());

        // 首次写入 expectedVersion=0 -> version=1
        HttpResponse<String> p1 = putJson(user, "/api/v1/me/cinema-progress", """
                {"sourceKey":"demo_src","vodId":"9001","title":"星际穿越",
                 "coverUrl":"/api/v1/cinema/douban-poster?url=x",
                 "lineIndex":0,"lineName":"主线路","ordinal":2,"episodeLabel":"第2集",
                 "positionMs":125000,"durationMs":3600000,"expectedVersion":0}
                """);
        assertEquals(200, p1.statusCode());
        assertEquals(1, mapper.readTree(p1.body()).path("version").asInt());

        // 乐观锁更新 expectedVersion=1 -> version=2
        HttpResponse<String> p2 = putJson(user, "/api/v1/me/cinema-progress", """
                {"sourceKey":"demo_src","vodId":"9001","title":"星际穿越",
                 "lineIndex":0,"ordinal":3,"episodeLabel":"第3集",
                 "positionMs":240000,"durationMs":3600000,"expectedVersion":1}
                """);
        assertEquals(200, p2.statusCode());
        assertEquals(2, mapper.readTree(p2.body()).path("version").asInt());

        // 过期 expectedVersion=1 -> 409 PROGRESS_CONFLICT 且 details.current 携带 version=2 快照
        HttpResponse<String> conflict = putJson(user, "/api/v1/me/cinema-progress", """
                {"sourceKey":"demo_src","vodId":"9001","title":"星际穿越",
                 "lineIndex":0,"ordinal":1,"positionMs":1000,"expectedVersion":1}
                """);
        assertEquals(409, conflict.statusCode());
        JsonNode conflictJson = mapper.readTree(conflict.body());
        assertEquals("PROGRESS_CONFLICT", conflictJson.path("code").asText());
        assertEquals(2, conflictJson.path("details").path("current").path("version").asInt());
        assertEquals(240000L, conflictJson.path("details").path("current").path("positionMs").asLong());

        // /api/v1/me/history 与 /api/v1/me/continue 均包含 cinema-watch
        JsonNode hist = mapper.readTree(get(user, "/api/v1/me/history?limit=20").body());
        assertTrue(hist.isArray() && hist.size() >= 1);
        assertEquals("cinema-watch", hist.get(0).path("type").asText());
        assertEquals("9001", hist.get(0).path("vodId").asText());
        assertEquals(3, hist.get(0).path("ordinal").asInt());

        JsonNode cont = mapper.readTree(get(user, "/api/v1/me/continue?limit=20").body());
        assertTrue(cont.isArray() && cont.size() >= 1);
        assertEquals("cinema-watch", cont.get(0).path("type").asText());

        // 取消收藏保留观看历史与进度
        assertEquals(204, delete(user, "/api/v1/me/favorites/cinema?sourceKey=demo_src&vodId=9001").statusCode());
        assertEquals(0, mapper.readTree(get(user, "/api/v1/me/favorites?type=cinema").body()).size());
        assertEquals(200, get(user, "/api/v1/me/cinema-progress/item?sourceKey=demo_src&vodId=9001").statusCode());

        // 3) 管理员交互式会话：Base58 订阅预检（dryRun）与导入 + SSRF 拦截 + Bearer API Token 403
        HttpClient admin = newClient();
        assertEquals(200, postJson(admin, "/api/v1/auth/login",
                "{\"login\":\"admin\",\"password\":\"cinema-p2-admin-pass\"}").statusCode());

        // 私网订阅 URL 被 400 拦截
        assertEquals(400, postJson(admin, "/api/v1/admin/cinema/sources/import-subscription",
                "{\"url\":\"http://127.0.0.1:8080/sub.txt\",\"mode\":\"merge\",\"dryRun\":true}").statusCode());

        String moonTvJson = """
                {
                  "cache_time": 7200,
                  "api_site": {
                    "sub_ok": {
                      "name": "公网订阅源",
                      "api": "https://93.184.216.34/api.php/provide/vod"
                    },
                    "sub_ssrf": {
                      "name": "内网恶意源",
                      "api": "http://127.0.0.1/api.php/provide/vod"
                    }
                  }
                }
                """;
        String base58Payload = Base58Codec.encode(moonTvJson.getBytes(StandardCharsets.UTF_8));

        // dryRun=true：返回预检结果，数据库仍为 0 条
        HttpResponse<String> dryResp = postJson(admin, "/api/v1/admin/cinema/sources/import-subscription",
                "{\"rawText\":\"" + base58Payload + "\",\"mode\":\"merge\",\"dryRun\":true}");
        assertEquals(200, dryResp.statusCode());
        JsonNode dryJson = mapper.readTree(dryResp.body());
        assertTrue(dryJson.path("dryRun").asBoolean());
        assertEquals("base58", dryJson.path("format").asText());
        assertEquals(1, dryJson.path("imported").asInt());
        assertEquals(1, dryJson.path("rejected").size());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM cinema_sources", Integer.class));

        // dryRun=false：真实入库 1 条，拦截 1 条
        HttpResponse<String> applyResp = postJson(admin, "/api/v1/admin/cinema/sources/import-subscription",
                "{\"rawText\":\"" + base58Payload + "\",\"mode\":\"merge\",\"dryRun\":false}");
        assertEquals(200, applyResp.statusCode());
        JsonNode applyJson = mapper.readTree(applyResp.body());
        assertFalse(applyJson.path("dryRun").asBoolean());
        assertEquals(1, applyJson.path("imported").asInt());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM cinema_sources", Integer.class));

        // 管理员签发受限 Bearer API Token 后仍不可调用 /import-subscription、/me/cinema-progress 与 /me/favorites/cinema（403）
        HttpResponse<String> tokenResp = postJson(admin, "/api/v1/me/api-tokens",
                "{\"name\":\"p2-token\",\"scopes\":[\"catalog:read\",\"animations:write\"]}");
        assertEquals(200, tokenResp.statusCode());
        String rawToken = mapper.readTree(tokenResp.body()).path("rawToken").asText();
        HttpRequest bearerSubReq = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/admin/cinema/sources/import-subscription"))
                .header("Authorization", "Bearer " + rawToken)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"rawText\":\"abc\",\"mode\":\"merge\",\"dryRun\":true}"))
                .build();
        assertEquals(403, newClient().send(bearerSubReq, HttpResponse.BodyHandlers.ofString()).statusCode());

        HttpRequest bearerProgReq = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/me/cinema-progress"))
                .header("Authorization", "Bearer " + rawToken)
                .GET()
                .build();
        assertEquals(403, newClient().send(bearerProgReq, HttpResponse.BodyHandlers.ofString()).statusCode());

        HttpRequest bearerFavReq = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/me/favorites?type=cinema"))
                .header("Authorization", "Bearer " + rawToken)
                .GET()
                .build();
        assertEquals(403, newClient().send(bearerFavReq, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    private static HttpClient newClient() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .build();
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient client, String path, String json) throws Exception {
        ensureCsrfCookie(client);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        attachCsrf(client, b);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> putJson(HttpClient client, String path, String json) throws Exception {
        ensureCsrfCookie(client);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(json));
        attachCsrf(client, b);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> putEmpty(HttpClient client, String path) throws Exception {
        ensureCsrfCookie(client);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .PUT(HttpRequest.BodyPublishers.noBody());
        attachCsrf(client, b);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(HttpClient client, String path) throws Exception {
        ensureCsrfCookie(client);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path)).DELETE();
        attachCsrf(client, b);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void ensureCsrfCookie(HttpClient client) throws Exception {
        if (findCsrfToken(client) == null) {
            get(client, "/api/v1/auth/config");
        }
    }

    private static void attachCsrf(HttpClient client, HttpRequest.Builder builder) {
        String xsrf = findCsrfToken(client);
        if (xsrf != null) {
            builder.header("X-XSRF-TOKEN", xsrf);
        }
    }

    private static String findCsrfToken(HttpClient client) {
        if (client.cookieHandler().orElse(null) instanceof CookieManager cm) {
            for (HttpCookie c : cm.getCookieStore().getCookies()) {
                if ("XSRF-TOKEN".equals(c.getName())) {
                    return URLDecoder.decode(c.getValue(), StandardCharsets.UTF_8);
                }
            }
        }
        return null;
    }
}
