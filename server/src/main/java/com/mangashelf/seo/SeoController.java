package com.mangashelf.seo;

import com.mangashelf.config.ApiException;
import com.mangashelf.identity.AuthUser;
import com.mangashelf.identity.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 搜索引擎（SEO）与生成式 AI 检索（GEO）HTTP 入口：
 * 路由、鉴权、缓存头与 Base URL 解析保留在 Controller，查询与渲染委托给 {@link SeoRenderService}。
 */
@RestController
@Profile("api")
public class SeoController {

    private static final Pattern SAFE_HOST = Pattern.compile("^[A-Za-z0-9.\\-:]{1,253}$");

    public record SeoStats(long animeCount, long mangaCount, long calendarCount) {}

    public record RankingEntry(
            int rank,
            String id,
            String title,
            String subtitle,
            String coverUrl,
            String href,
            String region,
            Double rating,
            int ratingCount,
            String remarks,
            List<String> tags) {}

    public record RankingPageResponse(
            String slug,
            String kind,
            String region,
            String title,
            String subtitle,
            String description,
            List<RankingEntry> items) {}

    public record IndexNowResult(int submittedCount, int httpStatus, String host, String keyLocation) {}

    private final SeoRenderService seo;

    private final String publicOrigin;

    SeoController(SeoRenderService seo) {
        this(seo, "");
    }

    @Autowired
    public SeoController(SeoRenderService seo, @Value("${MANGASHELF_SEO_ORIGIN:}") String origin) {
        this.seo = seo;
        this.publicOrigin = validatePublicOrigin(origin);
    }

    @GetMapping(value = "/robots.txt", produces = "text/plain; charset=utf-8")
    public ResponseEntity<String> robots(HttpServletRequest req) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS).cachePublic())
                .body(seo.robotsTxt(baseUrl(req)));
    }

    /** GEO 标准站点说明书（Markdown），供 ChatGPT / Perplexity / Claude / Kimi / DeepSeek 等 AI 引擎直接理解并引用。 */
    @GetMapping(value = "/llms.txt", produces = "text/markdown; charset=utf-8")
    public ResponseEntity<String> llmsTxt(HttpServletRequest req) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(30, TimeUnit.MINUTES).cachePublic())
                .body(seo.llmsTxt(baseUrl(req)));
    }

    /** IndexNow 密钥验证文件（配合 keyLocation 提交 Bing / Yandex / ChatGPT 搜索生态）。 */
    @GetMapping(value = "/indexnow-key.txt", produces = "text/plain; charset=utf-8")
    public ResponseEntity<String> indexNowKeyFile() {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(24, TimeUnit.HOURS).cachePublic())
                .body(seo.indexNowKey());
    }

    /** 管理员一键向 IndexNow 推送核心页面与最新高分作品 URL，加速 Bing / ChatGPT 搜索更新。 */
    @PostMapping("/api/v1/admin/seo/indexnow")
    public IndexNowResult pushIndexNow(@AuthUser CurrentUser user, HttpServletRequest req) {
        if (!user.isAdmin()) {
            throw new ApiException(403, "FORBIDDEN", "需要管理员权限。");
        }
        return seo.pushIndexNow(baseUrl(req));
    }

    @GetMapping("/api/v1/seo/stats")
    public ResponseEntity<SeoStats> publicStats() {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(10, TimeUnit.MINUTES).cachePublic())
                .body(seo.publicStats());
    }

    @GetMapping("/api/v1/seo/rankings/{slug}")
    public ResponseEntity<RankingPageResponse> rankingApi(@PathVariable String slug) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(10, TimeUnit.MINUTES).cachePublic())
                .body(seo.rankingPage(slug));
    }

    @GetMapping(value = "/sitemap.xml", produces = "application/xml; charset=utf-8")
    public ResponseEntity<String> sitemap(HttpServletRequest req) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(15, TimeUnit.MINUTES).cachePublic())
                .body(seo.sitemapXml(baseUrl(req)));
    }

    /**
     * 爬虫轻量预渲染入口：返回带完整语义标题、描述、Open Graph、JSON-LD 与站内可抓取正文的 HTML。
     * 带 Vary: User-Agent 与 public, max-age=0, must-revalidate，既满足搜索引擎/AI 公开收录要求，又防止 CDN 串缓存。
     */
    @GetMapping(value = "/api/v1/seo/render", produces = "text/html; charset=utf-8")
    public ResponseEntity<String> renderForCrawler(
            HttpServletRequest req,
            @RequestParam(defaultValue = "/") String path,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) String source) {
        String html = seo.renderForCrawler(baseUrl(req), path, kind, source);
        if (html == null) {
            return ResponseEntity.status(404)
                    .header("X-Robots-Tag", "noindex")
                    .header("Vary", "User-Agent")
                    .cacheControl(CacheControl.noStore())
                    .body("<!doctype html><html lang=zh><meta charset=utf-8><title>页面不存在</title><h1>页面不存在</h1></html>");
        }
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
                .header("Vary", "User-Agent")
                .header("CDN-Cache-Control", "no-store")
                .header("Cache-Control", "public, max-age=0, must-revalidate")
                .body(html);
    }

    static String deriveIndexNowKey(String platformId, String configured) {
        return SeoRenderService.deriveIndexNowKey(platformId, configured);
    }

    static String escapeXml(String s) {
        return SeoRenderService.escapeXml(s);
    }

    static String escapeJson(String s) {
        return SeoRenderService.escapeJson(s);
    }

    private String baseUrl(HttpServletRequest req) {
        return publicOrigin.isEmpty() ? resolveBaseUrl(req) : publicOrigin;
    }

    private static String validatePublicOrigin(String value) {
        if (value.isBlank()) return "";
        URI origin = URI.create(value.strip());
        if (origin.getHost() == null || origin.getUserInfo() != null || origin.getQuery() != null
                || origin.getFragment() != null || !List.of("", "/").contains(origin.getRawPath())
                || !("http".equals(origin.getScheme()) || "https".equals(origin.getScheme()))) {
            throw new IllegalArgumentException("MANGASHELF_SEO_ORIGIN 必须是 HTTP 或 HTTPS 站点源地址");
        }
        return origin.getScheme() + "://" + origin.getRawAuthority();
    }

    static String resolveBaseUrl(HttpServletRequest req) {
        String proto = firstHeaderValue(req.getHeader("X-Forwarded-Proto"));
        if (!"http".equalsIgnoreCase(proto) && !"https".equalsIgnoreCase(proto)) {
            proto = req.getScheme();
        }
        if (!"http".equalsIgnoreCase(proto) && !"https".equalsIgnoreCase(proto)) {
            proto = "https";
        }
        proto = proto.toLowerCase(Locale.ROOT);

        String host = firstHeaderValue(req.getHeader("X-Forwarded-Host"));
        if (host.isBlank()) host = firstHeaderValue(req.getHeader("Host"));
        if (host.isBlank() || !SAFE_HOST.matcher(host).matches()) {
            String serverName = req.getServerName() == null ? "localhost" : req.getServerName();
            int port = req.getServerPort();
            boolean defaultPort = ("http".equals(proto) && port == 80) || ("https".equals(proto) && port == 443) || port <= 0;
            host = defaultPort ? serverName : serverName + ":" + port;
        }
        return proto + "://" + host;
    }

    private static String firstHeaderValue(String raw) {
        if (raw == null || raw.isBlank()) return "";
        int comma = raw.indexOf(',');
        return (comma >= 0 ? raw.substring(0, comma) : raw).trim();
    }
}
