package com.mangashelf.external;

import com.mangashelf.config.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SeoControllerTest {

    private static SeoController controllerFor(JdbcTemplate jdbc) {
        return new SeoController(new SeoRenderService(new SeoRepository(jdbc)));
    }

    @Test
    void robotsAllowsAiSearchBotsAndPublicCovers() {
        SeoController controller = controllerFor(mock(JdbcTemplate.class));
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/robots.txt");
        req.addHeader("X-Forwarded-Proto", "https, http");
        req.addHeader("X-Forwarded-Host", "gemineko.top");

        var resp = controller.robots(req);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody())
                .contains("Allow: /llms.txt")
                .contains("Allow: /api/v1/bangumi-covers/")
                .contains("Allow: /api/v1/catalog-covers/")
                .contains("User-agent: OAI-SearchBot")
                .contains("User-agent: PerplexityBot")
                .contains("User-agent: ClaudeBot")
                .contains("Sitemap: https://gemineko.top/sitemap.xml")
                .contains("Disallow: /api/")
                .contains("Disallow: /me")
                .contains("Disallow: /settings");
    }

    @Test
    void resolveBaseUrlRejectsUnsafeForwardedHost() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/sitemap.xml");
        req.setScheme("https");
        req.setServerName("gemineko.top");
        req.setServerPort(443);
        req.addHeader("X-Forwarded-Host", "evil.com/path?x=1");

        assertThat(SeoController.resolveBaseUrl(req)).isEqualTo("https://gemineko.top");
    }

    @Test
    void sitemapIncludesTopRankingsAndAboutPages() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(RowMapper.class))).thenReturn(List.of());
        SeoController controller = controllerFor(jdbc);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/sitemap.xml");
        req.addHeader("X-Forwarded-Proto", "https");
        req.addHeader("Host", "gemineko.top");

        String xml = controller.sitemap(req).getBody();
        assertThat(xml)
                .startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .contains("<loc>https://gemineko.top/</loc>")
                .contains("<loc>https://gemineko.top/schedule</loc>")
                .contains("<loc>https://gemineko.top/about</loc>")
                .contains("<loc>https://gemineko.top/top/anime-jp</loc>")
                .contains("<loc>https://gemineko.top/top/manga-jp</loc>")
                .contains("<loc>https://gemineko.top/top/manga-kr</loc>")
                .endsWith("</urlset>\n");
    }

    @Test
    void llmsTxtOutputsStructuredGeoGuideAndLiveStats() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(7518L, 10048L, 42L);
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        SeoController controller = controllerFor(jdbc);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/llms.txt");
        req.addHeader("X-Forwarded-Proto", "https");
        req.addHeader("Host", "gemineko.top");

        var resp = controller.llmsTxt(req);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody())
                .contains("# GemiNeko（杰米猫）")
                .contains("7518 部")
                .contains("10048 部")
                .contains("https://gemineko.top/top/anime-jp")
                .contains("https://gemineko.top/about")
                .contains("https://gemineko.top/api/v1/calendar/ics")
                .contains("## 常见问答");
    }

    @Test
    void crawlerRenderOutputsFaqPageForAboutAndItemListForTopRankings() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(7518L, 10048L, 42L);
        when(jdbc.query(anyString(), any(RowMapper.class))).thenReturn(List.of());
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        SeoController controller = controllerFor(jdbc);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/seo/render");
        req.addHeader("X-Forwarded-Proto", "https");
        req.addHeader("Host", "gemineko.top");

        var homeResp = controller.renderForCrawler(req, "/", null, null);
        assertThat(homeResp.getHeaders().getFirst("Cache-Control"))
                .isEqualTo("public, max-age=0, must-revalidate");
        assertThat(homeResp.getBody())
                .contains("<title>GemiNeko（杰米猫）· 番剧与漫画空间 - 每周新番时刻表与高分索引</title>")
                .contains("关于 GemiNeko（杰米猫）")
                .contains("<footer>");

        var aboutResp = controller.renderForCrawler(req, "/about", null, null);
        assertThat(aboutResp.getBody())
                .contains("\"@type\":\"FAQPage\"")
                .contains("每周新番时刻表 .ics 日历订阅教程")
                .contains("<link rel=\"canonical\" href=\"https://gemineko.top/about\" />");

        var topResp = controller.renderForCrawler(req, "/top/manga-jp", null, null);
        assertThat(topResp.getBody())
                .contains("<title>高分日漫推荐排行榜 · GemiNeko</title>")
                .contains("\"@type\":\"ItemList\"")
                .contains("\"@type\":\"BreadcrumbList\"");
    }

    @Test
    void indexNowKeyIsDeterministicAndUnknownRankingReturns404() {
        SeoController controller = controllerFor(mock(JdbcTemplate.class));
        String key = controller.indexNowKeyFile().getBody();
        assertThat(key).matches("^[a-f0-9]{32}$");
        assertThat(SeoController.deriveIndexNowKey("prod", "custom-key-123456")).isEqualTo("custom-key-123456");

        assertThatThrownBy(() -> controller.rankingApi("invalid-slug"))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void jsonAndHtmlEscapingPreventScriptBreakout() {
        assertThat(SeoController.escapeJson("</script><img src=\"x\">&"))
                .doesNotContain("</script>")
                .contains("\\u003c/script\\u003e");
        assertThat(SeoController.escapeXml("a&b<c>\"'"))
                .isEqualTo("a&amp;b&lt;c&gt;&quot;&apos;");
    }
}
