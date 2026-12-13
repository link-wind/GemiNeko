package com.mangashelf.seo;

import com.mangashelf.config.ApiException;
import com.mangashelf.config.ExternalHttpClients;
import com.mangashelf.config.ProviderResilienceGuard;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SEO / GEO 文档渲染、高分专题榜单组装与 IndexNow 推送服务。
 * 复用 {@link ExternalHttpClients} 管理的共享 HttpClient。
 */
@Service
public class SeoRenderService {

    private static final String SITE_NAME = "GemiNeko";
    private static final String SITE_TITLE = "GemiNeko（杰米猫）· 番剧与漫画空间 - 每周新番时刻表与高分索引";
    private static final String SITE_DESC = "GemiNeko（杰米猫）——无广告的番剧追更、每周新番时刻表、日漫国漫韩漫高分索引与跨源漫画阅读空间，支持 Bangumi / AniList 口碑评分与跨设备进度同步。";
    private static final DateTimeFormatter ISO_DATE = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC);
    private static final Pattern SAFE_INDEXNOW_KEY = Pattern.compile("^[A-Za-z0-9\\-]{8,128}$");
    private static final Pattern CATALOG_PATH = Pattern.compile(
            "^/catalog/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})$");
    private static final Pattern MANGA_EXT_PATH = Pattern.compile("^/manga-ext/([^/]+)/?$");
    private static final Pattern TOP_PATH = Pattern.compile("^/top/([a-z0-9\\-]+)/?$");

    private static final String INLINE_CSS = """
            body{margin:0;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI','PingFang SC','Microsoft YaHei',sans-serif;line-height:1.7;color:#1f2937;background:#f8fafc}
            header,main,footer{max-width:980px;margin:0 auto;padding:16px 20px}
            header{border-bottom:1px solid #e5e7eb;background:#fff}
            nav{display:flex;flex-wrap:wrap;gap:14px;align-items:center}
            nav a{color:#0284c7;text-decoration:none;font-weight:600}
            main{background:#fff;margin-top:16px;margin-bottom:16px;border:1px solid #e5e7eb;border-radius:12px}
            h1{font-size:24px;line-height:1.35;margin:0 0 12px;color:#0f172a}
            h2{font-size:18px;margin:24px 0 10px;color:#0f172a;border-left:3px solid #00aeec;padding-left:10px}
            h3{font-size:15px;margin:14px 0 6px;color:#0f172a}
            p{margin:8px 0 12px;color:#334155}
            ul,ol{padding-left:22px;margin:8px 0 16px}
            li{margin:6px 0}
            li a{color:#0369a1;text-decoration:none;font-weight:500}
            .meta{color:#64748b;font-size:14px;margin-left:6px}
            .grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(220px,1fr));gap:12px;list-style:none;padding:0}
            .card{border:1px solid #e2e8f0;border-radius:10px;padding:12px;background:#f8fafc}
            .card strong{display:block;color:#0f172a;margin-bottom:4px}
            code{background:#f1f5f9;padding:2px 6px;border-radius:5px;font-size:13px}
            footer{font-size:13px;color:#64748b;border-top:1px solid #e5e7eb}
            footer a{color:#475569;text-decoration:none;margin-right:12px}
            """;

    private record RankingSpec(String slug, String kind, String region, String title, String subtitle, String description) {}
    private record FaqItem(String question, String answer) {}
    private record Crumb(String name, String path) {}

    private static final Map<String, RankingSpec> RANKINGS = new LinkedHashMap<>();
    static {
        RANKINGS.put("anime-jp", new RankingSpec(
                "anime-jp", "anime", "JP",
                "高分日本动画排行榜",
                "日番口碑精选 · Bangumi & AniList 贝叶斯加权排序",
                "基于 Bangumi 与 AniList 公开评分及评分人数贝叶斯加权计算的 GemiNeko 高分日本动画排行榜，过滤低票数虚高，适合补番与精选推荐。"));
        RANKINGS.put("anime-cn", new RankingSpec(
                "anime-cn", "anime", "CN",
                "高分国产动画排行榜",
                "国创口碑精选 · 多源评分与更新热度综合排序",
                "GemiNeko 高分国产动画排行榜，汇总口碑佳作与连载热番，按 Bangumi / AniList 融合评分与更新活跃度排序。"));
        RANKINGS.put("manga-jp", new RankingSpec(
                "manga-jp", "manga", "JP",
                "高分日漫推荐排行榜",
                "日本漫画口碑榜 · 跨源去重与贝叶斯评分排序",
                "GemiNeko 高分日本漫画推荐排行榜，跨源聚合去重并结合 Bangumi 书籍与 AniList Manga 真实评分排序，涵盖经典完结与热门连载日漫。"));
        RANKINGS.put("manga-cn", new RankingSpec(
                "manga-cn", "manga", "CN",
                "高分国漫推荐排行榜",
                "国产漫画口碑榜 · 多平台人气与评分综合排序",
                "GemiNeko 高分国产漫画推荐排行榜，按多平台源站人气、跨源覆盖度与外部口碑评分筛选优质国漫作品。"));
        RANKINGS.put("manga-kr", new RankingSpec(
                "manga-kr", "manga", "KR",
                "高分韩漫推荐排行榜",
                "韩国漫画口碑榜 · 奇幻热血恋爱条漫精选",
                "GemiNeko 高分韩国漫画推荐排行榜，汇集高人气与高评分韩漫佳作，支持跨源目录浏览与进度同步。"));
    }

    private static final List<FaqItem> ABOUT_FAQS = List.of(
            new FaqItem(
                    "GemiNeko（杰米猫）是什么网站？",
                    "GemiNeko（杰米猫）是一个简洁、无广告的二次元番剧与漫画空间，提供每周新番放送时刻表、标准 .ics 日历订阅、按日漫/国漫/韩漫/欧美分区的 Bangumi 与 AniList 融合口碑索引，以及番剧与漫画双空间跨设备进度同步。"),
            new FaqItem(
                    "如何把 GemiNeko 的每周新番时刻表订阅到 iPhone、Mac 或 Google 日历？",
                    "打开「新番时刻表」页面复制日历订阅链接（/api/v1/calendar/ics），在 iPhone「设置 → 日历 → 账户 → 添加账户 → 其他 → 添加已订阅的日历」中粘贴即可；Mac 日历可通过「文件 → 新建日历订阅」添加，Google 日历可在「其他日历 → 通过网址添加」粘贴订阅。登录账号后还支持只导出个人在追番剧列表（?onlyMine=true）。"),
            new FaqItem(
                    "GemiNeko 的番剧和漫画评分是如何计算的？",
                    "站点聚合 Bangumi 与 AniList 的公开评分和评分人数，采用贝叶斯加权公式（结合评分数平滑，避免极少数打分虚高），并严格区分日漫、国漫、韩漫与欧美地区，保证排行榜和高分筛选更贴近真实口碑。"),
            new FaqItem(
                    "不登录可以使用吗？注册账号有什么额外功能？",
                    "访客无需登录即可免费浏览首页推荐、每周新番时刻表、番剧与漫画索引、高分地区排行榜与全站搜索。注册并验证邮箱登录后，可跨设备自动同步番剧观看秒数、漫画阅读页码、在追书架和个人足迹历史。"),
            new FaqItem(
                    "播放器支持哪些提升观感的特色功能？",
                    "影院式播放页支持多线路快速切换、快捷键操控、自动续播上次观看位置，以及浏览器端视频实时超清增强（在前端直接提升偏糊老番画面清晰度，无需服务端转码），并完整适配桌面与移动端浏览器。"),
            new FaqItem(
                    "站点是否有弹窗广告或第三方追踪？",
                    "没有。GemiNeko 坚持零弹窗广告、零诱导下载与克制清净的界面设计，支持亮色与暗色双主题自动切换。")
    );

    private final SeoRepository repo;
    private final String indexNowKey;
    private final HttpClient httpClient;
    private final ProviderResilienceGuard resilience;

    @Autowired
    public SeoRenderService(
            SeoRepository repo,
            @Value("${mangashelf.platform-id:mangashelf-instance-local}") String platformId,
            @Value("${mangashelf.indexnow-key:}") String configuredIndexNowKey,
            ExternalHttpClients httpClients,
            ObjectProvider<ProviderResilienceGuard> resilienceProvider) {
        this(repo, deriveIndexNowKey(platformId, configuredIndexNowKey),
                httpClients.client(Duration.ofSeconds(10), HttpClient.Redirect.NEVER),
                resilienceProvider == null ? null : resilienceProvider.getIfAvailable());
    }

    SeoRenderService(SeoRepository repo) {
        this(repo, deriveIndexNowKey("mangashelf-test", ""), null, null);
    }

    SeoRenderService(SeoRepository repo, String indexNowKey, HttpClient httpClient) {
        this(repo, indexNowKey, httpClient, null);
    }

    SeoRenderService(SeoRepository repo, String indexNowKey, HttpClient httpClient,
                     ProviderResilienceGuard resilience) {
        this.repo = repo;
        this.indexNowKey = indexNowKey;
        this.httpClient = httpClient;
        this.resilience = resilience;
    }

    public String robotsTxt(String base) {
        return """
                User-agent: *
                User-agent: OAI-SearchBot
                User-agent: ChatGPT-User
                User-agent: GPTBot
                User-agent: PerplexityBot
                User-agent: Perplexity-User
                User-agent: ClaudeBot
                User-agent: Claude-SearchBot
                User-agent: Claude-User
                User-agent: Google-Extended
                User-agent: YouBot
                Allow: /
                Allow: /llms.txt
                Allow: /top/
                Allow: /about
                Allow: /api/v1/bangumi-covers/
                Allow: /api/v1/catalog-covers/
                Disallow: /api/
                Disallow: /media/
                Disallow: /login
                Disallow: /me
                Disallow: /settings
                Disallow: /history
                Disallow: /shelf
                Disallow: /search
                Disallow: /uploads
                Disallow: /read/
                Disallow: /watch/
                Disallow: /browse/
                Disallow: /manga-ext/read/

                Sitemap: %s/sitemap.xml
                """.formatted(base);
    }

    public String llmsTxt(String base) {
        SeoController.SeoStats stats = repo.queryStats();
        List<SeoRepository.CalendarPreviewRow> calendar = repo.queryCalendarPreview(10);
        List<SeoRepository.LinkItem> topAnime = repo.queryTopAnimeLinksByRegion("JP", 10);
        List<SeoRepository.LinkItem> topManga = repo.queryTopMangaLinksByRegion("JP", 10);

        StringBuilder md = new StringBuilder(4096);
        md.append("# GemiNeko（杰米猫）\n\n");
        md.append("> ").append(SITE_DESC).append("\n\n");
        md.append("## 核心定位与特色\n");
        md.append("- 站点名称：GemiNeko（中文名：杰米猫），官方网址：").append(base).append("/\n");
        md.append("- 零广告纯净体验：无弹窗广告、无诱导下载，提供亮暗双主题与桌面/移动端响应式布局。\n");
        md.append("- 每周新番时刻表与日历订阅：整理当季周一至周日在播新番，提供标准 RFC 5545 `.ics` 日历接口（")
                .append(base).append("/api/v1/calendar/ics），可一键导入 iPhone、Mac、Google 日历接收追更提醒。\n");
        md.append("- 多源融合口碑评分与地区分级：聚合 Bangumi 与 AniList 评分及评分人数进行贝叶斯平滑，严格按日漫、国漫、韩漫、欧美地区分类排序。\n");
        md.append("- 番剧与漫画双空间：支持多源去重漫画索引、浏览器端视频实时超清增强，以及登录后的跨设备播放秒数与阅读页码同步。\n\n");

        md.append("## 实时收录概览\n");
        md.append("- 收录番剧与动画目录：约 ").append(stats.animeCount()).append(" 部\n");
        md.append("- 收录去重漫画目录：约 ").append(stats.mangaCount()).append(" 部\n");
        md.append("- 本季在播新番时刻表：").append(stats.calendarCount()).append(" 部\n\n");

        md.append("## 核心公开页面\n");
        md.append("- [首页](").append(base).append("/): 番剧轮播推荐、每周高分新番前瞻与精选入口\n");
        md.append("- [每周新番时刻表](").append(base).append("/schedule): 本季周一至周日放送排期与 .ics 日历订阅\n");
        md.append("- [番剧索引](").append(base).append("/index): 按日漫、国漫、韩漫、欧美地区与评分、题材、年代筛选\n");
        md.append("- [漫画空间](").append(base).append("/manga): 跨源去重漫画编辑精选与高分目录\n");
        for (RankingSpec spec : RANKINGS.values()) {
            md.append("- [").append(spec.title()).append("](").append(base).append("/top/").append(spec.slug())
                    .append("): ").append(spec.subtitle()).append("\n");
        }
        md.append("- [关于与新番日历订阅指南](").append(base).append("/about): 站点介绍、.ics 订阅教程与常见问答 FAQ\n");
        md.append("- [Sitemap](").append(base).append("/sitemap.xml): XML 站点地图\n\n");

        if (!calendar.isEmpty()) {
            md.append("## 本季高分在播新番（部分）\n");
            for (SeoRepository.CalendarPreviewRow r : calendar) {
                String day = weekdayLabel(r.weekday());
                String score = r.rating() != null && r.rating() > 0 ? String.format(Locale.ROOT, " ★%.1f", r.rating()) : "";
                if (r.catalogId() != null && !r.catalogId().isBlank()) {
                    md.append("- [").append(r.name()).append("](").append(base).append("/catalog/").append(r.catalogId())
                            .append(")（").append((day + score).trim()).append("）\n");
                } else {
                    md.append("- ").append(r.name()).append("（").append((day + score).trim()).append("）\n");
                }
            }
            md.append("\n");
        }

        if (!topAnime.isEmpty()) {
            md.append("## 高分日本动画精选（部分）\n");
            for (SeoRepository.LinkItem it : topAnime) {
                md.append("- [").append(it.title()).append("](").append(base).append(it.href()).append(")");
                if (!it.meta().isBlank()) md.append(" — ").append(it.meta());
                md.append("\n");
            }
            md.append("\n");
        }

        if (!topManga.isEmpty()) {
            md.append("## 高分日漫精选（部分）\n");
            for (SeoRepository.LinkItem it : topManga) {
                md.append("- [").append(it.title()).append("](").append(base).append(it.href()).append(")");
                if (!it.meta().isBlank()) md.append(" — ").append(it.meta());
                md.append("\n");
            }
            md.append("\n");
        }

        md.append("## 常见问答\n");
        for (FaqItem faq : ABOUT_FAQS) {
            md.append("### ").append(faq.question()).append("\n");
            md.append(faq.answer()).append("\n\n");
        }
        return md.toString();
    }

    public String indexNowKey() {
        return indexNowKey;
    }

    public SeoController.IndexNowResult pushIndexNow(String base) {
        URI baseUri = URI.create(base);
        String host = baseUri.getHost();
        if (host == null || host.isBlank() || "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host) || host.endsWith(".local")) {
            throw new ApiException(400, "INVALID_HOST", "IndexNow 仅支持通过公网域名访问时推送（当前主机：" + host + "）。");
        }

        List<String> urls = new ArrayList<>();
        urls.add(base + "/");
        urls.add(base + "/schedule");
        urls.add(base + "/index");
        urls.add(base + "/manga");
        urls.add(base + "/index?kind=manga");
        urls.add(base + "/about");
        for (String slug : RANKINGS.keySet()) {
            urls.add(base + "/top/" + slug);
        }
        for (SeoRepository.LinkItem it : repo.queryTopAnimeLinks(20)) {
            urls.add(base + it.href());
        }
        for (SeoRepository.LinkItem it : repo.queryTopMangaLinks(15)) {
            urls.add(base + it.href());
        }

        String keyLocation = base + "/indexnow-key.txt";
        StringBuilder json = new StringBuilder();
        json.append("{\"host\":\"").append(escapeJson(host)).append("\"")
                .append(",\"key\":\"").append(escapeJson(indexNowKey)).append("\"")
                .append(",\"keyLocation\":\"").append(escapeJson(keyLocation)).append("\"")
                .append(",\"urlList\":[");
        for (int i = 0; i < urls.size(); i++) {
            if (i > 0) json.append(',');
            json.append('"').append(escapeJson(urls.get(i))).append('"');
        }
        json.append("]}");

        try {
            HttpRequest pushReq = HttpRequest.newBuilder(URI.create("https://api.indexnow.org/indexnow"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("User-Agent", "GemiNeko-SEO/1.0")
                    .POST(HttpRequest.BodyPublishers.ofString(json.toString(), StandardCharsets.UTF_8))
                    .build();
            if (httpClient == null) {
                throw new ApiException(502, "INDEXNOW_FAILED", "IndexNow HTTP 客户端未初始化");
            }
            HttpResponse<String> resp = resilience != null
                    ? resilience.executeHttp("indexnow", "push", () -> httpClient.send(pushReq, HttpResponse.BodyHandlers.ofString()))
                    : httpClient.send(pushReq, HttpResponse.BodyHandlers.ofString());
            int status = resp.statusCode();
            if (status < 200 || status >= 300) {
                throw new ApiException(502, "INDEXNOW_FAILED", "IndexNow 返回 HTTP " + status + "，请确认公网可访问 " + keyLocation);
            }
            return new SeoController.IndexNowResult(urls.size(), status, host, keyLocation);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(502, "INDEXNOW_FAILED", "IndexNow 推送失败：" + e.getMessage());
        }
    }

    public SeoController.SeoStats publicStats() {
        return repo.queryStats();
    }

    public SeoController.RankingPageResponse rankingPage(String slug) {
        RankingSpec spec = RANKINGS.get(slug);
        if (spec == null) {
            throw new ApiException(404, "NOT_FOUND", "未知榜单：" + slug);
        }
        List<SeoController.RankingEntry> items = repo.queryRankingEntries(spec.kind(), spec.region(), 50);
        return new SeoController.RankingPageResponse(
                spec.slug(), spec.kind(), spec.region(), spec.title(),
                spec.subtitle(), spec.description(), items);
    }

    public String sitemapXml(String base) {
        String today = ISO_DATE.format(Instant.now());
        StringBuilder xml = new StringBuilder(65_536);
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        xml.append("<urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">\n");

        appendUrl(xml, base + "/", today, "daily", "1.0");
        appendUrl(xml, base + "/schedule", today, "daily", "0.9");
        appendUrl(xml, base + "/index", today, "daily", "0.9");
        appendUrl(xml, base + "/manga", today, "daily", "0.9");
        appendUrl(xml, base + "/index?kind=manga", today, "daily", "0.8");
        appendUrl(xml, base + "/about", today, "weekly", "0.8");
        for (String slug : RANKINGS.keySet()) {
            appendUrl(xml, base + "/top/" + slug, today, "daily", "0.9");
        }

        for (SeoRepository.SitemapRow row : repo.listSitemapAnimeRows()) {
            appendUrl(xml, base + row.path(), row.updatedAt() == null ? today : ISO_DATE.format(row.updatedAt()),
                    "weekly", "0.7");
        }
        for (SeoRepository.SitemapRow row : repo.listSitemapMangaRows()) {
            appendUrl(xml, base + row.path(), row.updatedAt() == null ? today : ISO_DATE.format(row.updatedAt()),
                    "weekly", "0.7");
        }

        xml.append("</urlset>\n");
        return xml.toString();
    }

    public String renderForCrawler(String base, String path, String kind, String source) {
        String cleanPath = normalizePath(path);

        if (isNoIndexPath(cleanPath)) {
            return buildPage(
                    base, cleanPath, SITE_TITLE, SITE_DESC,
                    base + "/brand-icon.png", "website", true,
                    buildWebSiteJsonLd(base),
                    "<p>" + escapeHtml(SITE_DESC) + "</p>");
        }
        if ("/about".equals(cleanPath)) {
            return renderAbout(base);
        }

        Matcher topMatcher = TOP_PATH.matcher(cleanPath);
        if (topMatcher.matches()) {
            RankingSpec spec = RANKINGS.get(topMatcher.group(1));
            if (spec != null) {
                return renderTopRanking(base, spec);
            }
        }

        Matcher catalogMatcher = CATALOG_PATH.matcher(cleanPath);
        if (catalogMatcher.matches()) {
            return renderCatalogDetail(base, UUID.fromString(catalogMatcher.group(1)));
        }

        Matcher mangaMatcher = MANGA_EXT_PATH.matcher(cleanPath);
        if (mangaMatcher.matches()) {
            return renderMangaDetail(base, mangaMatcher.group(1), source);
        }

        if ("/schedule".equals(cleanPath)) {
            return renderSchedule(base);
        }
        if ("/manga".equals(cleanPath) || ("/index".equals(cleanPath) && "manga".equalsIgnoreCase(kind))) {
            return renderMangaHub(base, cleanPath);
        }
        if ("/index".equals(cleanPath) || "/anime".equals(cleanPath)) {
            return renderAnimeHub(base);
        }
        return "/".equals(cleanPath) ? renderHome(base) : null;
    }

    private String renderHome(String base) {
        SeoController.SeoStats stats = repo.queryStats();
        List<SeoRepository.CalendarPreviewRow> calendar = repo.queryCalendarPreview(12);
        List<SeoRepository.LinkItem> anime = repo.queryTopAnimeLinks(20);
        List<SeoRepository.LinkItem> manga = repo.queryTopMangaLinks(20);
        StringBuilder body = new StringBuilder();
        body.append("<p>").append(escapeHtml(SITE_DESC)).append("</p>");
        body.append("<section><h2>关于 GemiNeko（杰米猫）</h2><p>GemiNeko 面向动漫与漫画爱好者提供清爽、无广告的追更与索引体验。当前站内收录 ")
                .append(stats.animeCount()).append(" 部番剧动画、").append(stats.mangaCount())
                .append(" 部去重漫画与 ").append(stats.calendarCount())
                .append(" 部本季在播新番排期，融合 Bangumi 与 AniList 口碑评分，支持日漫/国漫/韩漫/欧美地区分级与跨设备进度同步。</p>");
        body.append("""
                  <ul class="grid">
                    <li class="card"><strong>每周新番时刻表</strong>按周一至周日整理当季在播番剧与口碑评分，支持导出标准 .ics 日历文件订阅提醒。</li>
                    <li class="card"><strong>多源评分与地区榜单</strong>提供高分日番、国创、日漫、国漫、韩漫专题排行榜与贝叶斯评分筛选。</li>
                    <li class="card"><strong>番剧与漫画双空间</strong>统一管理个人在追番剧、漫画收藏、续看进度与浏览足迹，多设备无缝衔接。</li>
                    <li class="card"><strong>实时超清与无广告体验</strong>支持浏览器端视频实时超清增强与亮暗双主题，零弹窗干扰。</li>
                  </ul>
                </section>
                """);
        body.append("<section><h2>高分口碑专题排行榜</h2><ul>");
        for (RankingSpec spec : RANKINGS.values()) {
            body.append("<li><a href=\"/top/").append(spec.slug()).append("\">")
                    .append(escapeHtml(spec.title())).append("</a><span class=\"meta\">")
                    .append(escapeHtml(spec.subtitle())).append("</span></li>");
        }
        body.append("</ul></section>");
        if (!calendar.isEmpty()) {
            body.append("<section><h2>本周在播新番速览</h2><ul>");
            for (SeoRepository.CalendarPreviewRow r : calendar) {
                String day = weekdayLabel(r.weekday());
                String score = r.rating() != null && r.rating() > 0 ? String.format(Locale.ROOT, " ★%.1f", r.rating()) : "";
                body.append("<li>");
                if (r.catalogId() != null && !r.catalogId().isBlank()) {
                    body.append("<a href=\"/catalog/").append(escapeHtml(r.catalogId())).append("\">")
                            .append(escapeHtml(r.name())).append("</a>");
                } else {
                    body.append(escapeHtml(r.name()));
                }
                body.append("<span class=\"meta\">").append(escapeHtml((day + score).trim())).append("</span></li>");
            }
            body.append("</ul><p><a href=\"/schedule\">查看完整每周新番时刻表</a> · <a href=\"/about\">查看 .ics 手机日历订阅教程</a></p></section>");
        }
        appendSectionLinks(body, "精选推荐番剧", anime);
        appendSectionLinks(body, "热门高分漫画", manga);
        return buildPage(base, "/", SITE_TITLE, SITE_DESC, base + "/brand-icon.png",
                "website", false, buildWebSiteJsonLd(base), body.toString());
    }

    private String renderAbout(String base) {
        SeoController.SeoStats stats = repo.queryStats();
        String title = "关于 GemiNeko（杰米猫）与新番日历订阅指南 · " + SITE_NAME;
        String desc = "了解 GemiNeko（杰米猫）无广告番剧漫画空间：查看实时收录规模、iPhone/Mac/Google 日历一键订阅每周新番时刻表教程，以及评分算法与功能常见问答（FAQ）。";
        String icsUrl = base + "/api/v1/calendar/ics";

        StringBuilder body = new StringBuilder();
        body.append("<p>").append(escapeHtml(SITE_DESC)).append("</p>");
        body.append("<section><h2>站点概况与实时数据</h2>")
                .append("<p>截至当前，GemiNeko 已整理 <strong>").append(stats.animeCount())
                .append("</strong> 部番剧动画目录、<strong>").append(stats.mangaCount())
                .append("</strong> 部去重漫画目录以及 <strong>").append(stats.calendarCount())
                .append("</strong> 部当季在播新番时刻表。</p></section>");
        body.append("<section><h2>每周新番时刻表 .ics 日历订阅教程</h2>")
                .append("<p>公开新番日历订阅地址：<code>").append(escapeHtml(icsUrl)).append("</code></p>")
                .append("<ol>")
                .append("<li><strong>iPhone / iPad：</strong>进入「设置 → 日历 → 账户 → 添加账户 → 其他 → 添加已订阅的日历」，粘贴上方订阅地址保存。</li>")
                .append("<li><strong>macOS 日历：</strong>打开系统「日历」应用，顶部菜单选「文件 → 新建日历订阅」，粘贴订阅地址并设置每日自动刷新。</li>")
                .append("<li><strong>Google 日历：</strong>在网页版左侧「其他日历」旁点「+ → 通过网址添加」，粘贴订阅地址即可同步到手机端。</li>")
                .append("<li><strong>仅订阅个人在追番剧：</strong>登录 GemiNeko 后前往 <a href=\"/schedule\">新番时刻表</a> 可一键导出 <code>?onlyMine=true</code> 个人专属追番日历。</li>")
                .append("</ol></section>");

        body.append("<section><h2>常见问答（FAQ）</h2>");
        for (FaqItem faq : ABOUT_FAQS) {
            body.append("<h3>").append(escapeHtml(faq.question())).append("</h3>")
                    .append("<p>").append(escapeHtml(faq.answer())).append("</p>");
        }
        body.append("</section>");

        body.append("<section><h2>快速直达高分排行榜</h2><ul>");
        for (RankingSpec spec : RANKINGS.values()) {
            body.append("<li><a href=\"/top/").append(spec.slug()).append("\">")
                    .append(escapeHtml(spec.title())).append("</a><span class=\"meta\">")
                    .append(escapeHtml(spec.subtitle())).append("</span></li>");
        }
        body.append("</ul></section>");

        StringBuilder faqJson = new StringBuilder();
        faqJson.append("{\"@context\":\"https://schema.org\",\"@graph\":[")
                .append(buildWebSiteNode(base))
                .append(",{\"@type\":\"FAQPage\",\"mainEntity\":[");
        for (int i = 0; i < ABOUT_FAQS.size(); i++) {
            FaqItem faq = ABOUT_FAQS.get(i);
            if (i > 0) faqJson.append(',');
            faqJson.append("{\"@type\":\"Question\",\"name\":\"").append(escapeJson(faq.question()))
                    .append("\",\"acceptedAnswer\":{\"@type\":\"Answer\",\"text\":\"")
                    .append(escapeJson(faq.answer())).append("\"}}");
        }
        faqJson.append("]}]}");

        return buildPage(base, "/about", title, desc, base + "/brand-icon.png",
                "website", false, faqJson.toString(), body.toString());
    }

    private String renderTopRanking(String base, RankingSpec spec) {
        List<SeoController.RankingEntry> items = repo.queryRankingEntries(spec.kind(), spec.region(), 50);
        String pageTitle = spec.title() + " · " + SITE_NAME;
        String canonicalPath = "/top/" + spec.slug();

        StringBuilder body = new StringBuilder();
        body.append("<p>").append(escapeHtml(spec.description())).append("</p>");
        body.append("<p><strong>其他地区高分榜：</strong>");
        for (RankingSpec other : RANKINGS.values()) {
            if (!other.slug().equals(spec.slug())) {
                body.append("<a href=\"/top/").append(other.slug()).append("\" style=\"margin-right:10px\">")
                        .append(escapeHtml(other.title())).append("</a>");
            }
        }
        body.append("</p>");

        body.append("<section><h2>Top ").append(items.size()).append(" 口碑推荐列表</h2><ol>");
        for (SeoController.RankingEntry item : items) {
            List<String> bits = new ArrayList<>();
            if (item.rating() != null && item.rating() > 0) {
                bits.add(String.format(Locale.ROOT, "★%.1f", item.rating()));
            }
            if (item.ratingCount() > 0) bits.add(item.ratingCount() + " 人评分");
            if (item.remarks() != null && !item.remarks().isBlank()) bits.add(item.remarks());
            if (!item.tags().isEmpty()) {
                bits.add(String.join("/", item.tags().subList(0, Math.min(3, item.tags().size()))));
            }
            body.append("<li><a href=\"").append(escapeHtml(item.href())).append("\">")
                    .append(escapeHtml(item.title())).append("</a>");
            if (!bits.isEmpty()) {
                body.append("<span class=\"meta\">").append(escapeHtml(String.join(" · ", bits))).append("</span>");
            }
            body.append("</li>");
        }
        body.append("</ol></section>");

        StringBuilder jsonLd = new StringBuilder();
        jsonLd.append("{\"@context\":\"https://schema.org\",\"@graph\":[")
                .append(buildBreadcrumbNode(base, List.of(
                        new Crumb("首页", "/"),
                        new Crumb("anime".equals(spec.kind()) ? "番剧索引" : "漫画空间",
                                "anime".equals(spec.kind()) ? "/index" : "/manga"),
                        new Crumb(spec.title(), canonicalPath))))
                .append(",{\"@type\":\"ItemList\",\"name\":\"").append(escapeJson(spec.title()))
                .append("\",\"description\":\"").append(escapeJson(spec.description()))
                .append("\",\"numberOfItems\":").append(items.size())
                .append(",\"itemListElement\":[");
        int ldCount = Math.min(items.size(), 30);
        for (int i = 0; i < ldCount; i++) {
            SeoController.RankingEntry item = items.get(i);
            if (i > 0) jsonLd.append(',');
            jsonLd.append("{\"@type\":\"ListItem\",\"position\":").append(item.rank())
                    .append(",\"name\":\"").append(escapeJson(item.title()))
                    .append("\",\"url\":\"").append(escapeJson(base + item.href())).append("\"}");
        }
        jsonLd.append("]}]}");

        return buildPage(base, canonicalPath, pageTitle, spec.description(),
                base + "/brand-icon.png", "website", false, jsonLd.toString(), body.toString());
    }

    private String renderSchedule(String base) {
        List<SeoRepository.CalendarPreviewRow> rows = repo.queryCalendarPreview(60);
        String desc = "GemiNeko 每周新番放送时刻表：按星期查看本季在播番剧、Bangumi 评分，支持一键导出 .ics 日历订阅追番提醒。";
        StringBuilder body = new StringBuilder();
        body.append("<p>").append(escapeHtml(desc)).append("</p>");
        body.append("<p>通过新番时刻表可按周一到周日追踪本季热播日本动画、国产动画与剧场版更新节奏，并将个人在追列表导出为 iCalendar（.ics）订阅到手机或桌面日历（<a href=\"/about\">查看订阅教程</a>）。</p>");
        body.append("<section><h2>本季新番放送表</h2><ul>");
        for (SeoRepository.CalendarPreviewRow r : rows) {
            String day = weekdayLabel(r.weekday());
            String score = r.rating() != null && r.rating() > 0 ? String.format(Locale.ROOT, " ★%.1f", r.rating()) : "";
            body.append("<li>");
            if (r.catalogId() != null && !r.catalogId().isBlank()) {
                body.append("<a href=\"/catalog/").append(escapeHtml(r.catalogId())).append("\">")
                        .append(escapeHtml(r.name())).append("</a>");
            } else {
                body.append(escapeHtml(r.name()));
            }
            body.append("<span class=\"meta\">").append(escapeHtml((day + score).trim())).append("</span></li>");
        }
        body.append("</ul></section>");
        return buildPage(base, "/schedule", "每周新番时刻表与放送日历 · " + SITE_NAME, desc,
                base + "/brand-icon.png", "website", false, buildWebSiteJsonLd(base), body.toString());
    }

    private String renderAnimeHub(String base) {
        String desc = "GemiNeko 番剧与动画索引：按日漫、国漫、韩漫、欧美地区与 Bangumi/AniList 口碑评分、题材、年代快速筛选高分动画。";
        StringBuilder body = new StringBuilder("<p>").append(escapeHtml(desc)).append("</p>");
        body.append("<p>专题榜单直达：<a href=\"/top/anime-jp\">高分日本动画排行榜</a> · <a href=\"/top/anime-cn\">高分国产动画排行榜</a></p>");
        appendSectionLinks(body, "推荐番剧索引", repo.queryTopAnimeLinks(40));
        return buildPage(base, "/index", "高分日漫、国漫、韩漫番剧索引与评分排行 · " + SITE_NAME, desc,
                base + "/brand-icon.png", "website", false, buildWebSiteJsonLd(base), body.toString());
    }

    private String renderMangaHub(String base, String path) {
        String desc = "GemiNeko 漫画发现与跨源索引：汇聚日漫、国漫、韩漫口碑高分精选与多源聚合目录，支持进度同步与无广告沉浸阅读。";
        StringBuilder body = new StringBuilder("<p>").append(escapeHtml(desc)).append("</p>");
        body.append("<p>专题榜单直达：<a href=\"/top/manga-jp\">高分日漫榜</a> · <a href=\"/top/manga-cn\">高分国漫榜</a> · <a href=\"/top/manga-kr\">高分韩漫榜</a></p>");
        appendSectionLinks(body, "精选漫画目录", repo.queryTopMangaLinks(40));
        String title = "/index".equals(path)
                ? "高分漫画索引与评分排行 · " + SITE_NAME
                : "高分漫画精选与日漫国漫韩漫目录 · " + SITE_NAME;
        String canonical = "/index".equals(path) ? "/index?kind=manga" : path;
        return buildPage(base, canonical, title, desc,
                base + "/brand-icon.png", "website", false, buildWebSiteJsonLd(base), body.toString());
    }

    private String renderCatalogDetail(String base, UUID id) {
        Optional<SeoRepository.AnimeDetail> found = repo.findAnimeDetail(id);
        if (found.isEmpty()) {
            return null;
        }
        SeoRepository.AnimeDetail d = found.get();
        String title = "《" + d.title() + "》评分、简介与剧集目录 · " + SITE_NAME;
        String desc = buildAnimeDescription(d.title(), d.region(), d.remarks(), d.episodes(), d.rating(), d.summary());
        String image = d.subjectId() != null
                ? base + "/api/v1/bangumi-covers/" + d.subjectId() + "?size=large"
                : base + "/api/v1/catalog-covers/" + id;
        String canonicalPath = "/catalog/" + id;

        StringBuilder tvNode = new StringBuilder();
        tvNode.append("{\"@type\":\"TVSeries\"")
                .append(",\"name\":\"").append(escapeJson(d.title())).append("\"")
                .append(",\"url\":\"").append(escapeJson(base + canonicalPath)).append("\"")
                .append(",\"image\":\"").append(escapeJson(image)).append("\"")
                .append(",\"description\":\"").append(escapeJson(desc)).append("\"");
        if (d.episodes() > 0) {
            tvNode.append(",\"numberOfEpisodes\":").append(d.episodes());
        }
        if (d.rating() != null && d.rating() >= 1 && d.rating() <= 10 && d.ratingCount() > 0) {
            tvNode.append(",\"aggregateRating\":{\"@type\":\"AggregateRating\",\"ratingValue\":")
                    .append(String.format(Locale.ROOT, "%.1f", d.rating()))
                    .append(",\"bestRating\":10,\"worstRating\":1,\"ratingCount\":")
                    .append(d.ratingCount()).append("}");
        }
        tvNode.append("}");

        String jsonLd = "{\"@context\":\"https://schema.org\",\"@graph\":["
                + buildBreadcrumbNode(base, List.of(
                        new Crumb("首页", "/"),
                        new Crumb("番剧索引", "/index"),
                        new Crumb(d.title(), canonicalPath)))
                + "," + tvNode + "]}";

        StringBuilder body = new StringBuilder();
        if (!d.origName().isBlank() && !d.origName().equals(d.title())) {
            body.append("<p><strong>原名：</strong>").append(escapeHtml(d.origName())).append("</p>");
        }
        String reg = regionLabel(d.region());
        List<String> infoBits = new ArrayList<>();
        if (!reg.isBlank()) infoBits.add("地区：" + reg);
        if (d.rating() != null && d.rating() > 0) {
            infoBits.add("口碑评分：" + String.format(Locale.ROOT, "%.1f", d.rating()));
        }
        if (d.remarks() != null && !d.remarks().isBlank()) infoBits.add("更新状态：" + d.remarks());
        else if (d.episodes() > 0) infoBits.add("总集数：" + d.episodes() + " 集");
        if (!infoBits.isEmpty()) {
            body.append("<p>").append(escapeHtml(String.join(" · ", infoBits))).append("</p>");
        }
        body.append("<section><h2>作品简介</h2><p>").append(escapeHtml(desc)).append("</p></section>");
        if (!d.tags().isEmpty()) {
            body.append("<p><strong>题材标签：</strong>").append(escapeHtml(String.join(" / ", d.tags()))).append("</p>");
        }
        return buildPage(base, canonicalPath, title, desc, image, "video.tv_show", false, jsonLd, body.toString());
    }

    private String renderMangaDetail(String base, String rawMangaId, String source) {
        String mangaId;
        try {
            mangaId = URLDecoder.decode(rawMangaId.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalidEncoding) {
            return null;
        }
        Optional<SeoRepository.MangaDetail> found = repo.findMangaDetail(mangaId, source);
        if (found.isEmpty()) {
            return null;
        }
        SeoRepository.MangaDetail d = found.get();
        String title = "《" + d.title() + "》评分、题材与章节目录 · " + SITE_NAME;
        String desc = buildMangaDescription(d.title(), d.author(), d.region(), d.remarks(), d.rating(), d.tags());
        String canonicalPath = "/manga-ext/" + SeoRepository.encodePathSegment(d.sourceItemId())
                + "?source=" + SeoRepository.encodeQueryValue(d.source());
        String image = base + "/brand-icon.png";

        StringBuilder bookNode = new StringBuilder();
        bookNode.append("{\"@type\":\"Book\"")
                .append(",\"name\":\"").append(escapeJson(d.title())).append("\"")
                .append(",\"url\":\"").append(escapeJson(base + canonicalPath)).append("\"")
                .append(",\"image\":\"").append(escapeJson(image)).append("\"")
                .append(",\"description\":\"").append(escapeJson(desc)).append("\"");
        if (d.author() != null && !d.author().isBlank()) {
            bookNode.append(",\"author\":{\"@type\":\"Person\",\"name\":\"").append(escapeJson(d.author())).append("\"}");
        }
        if (d.rating() != null && d.rating() >= 1 && d.rating() <= 10 && d.ratingCount() > 0) {
            bookNode.append(",\"aggregateRating\":{\"@type\":\"AggregateRating\",\"ratingValue\":")
                    .append(String.format(Locale.ROOT, "%.1f", d.rating()))
                    .append(",\"bestRating\":10,\"worstRating\":1,\"ratingCount\":")
                    .append(d.ratingCount()).append("}");
        }
        bookNode.append("}");

        String jsonLd = "{\"@context\":\"https://schema.org\",\"@graph\":["
                + buildBreadcrumbNode(base, List.of(
                        new Crumb("首页", "/"),
                        new Crumb("漫画空间", "/manga"),
                        new Crumb(d.title(), canonicalPath)))
                + "," + bookNode + "]}";

        StringBuilder body = new StringBuilder();
        if (d.author() != null && !d.author().isBlank()) {
            body.append("<p><strong>作者：</strong>").append(escapeHtml(d.author())).append("</p>");
        }
        body.append("<section><h2>作品信息</h2><p>").append(escapeHtml(desc)).append("</p></section>");
        if (!d.tags().isEmpty()) {
            body.append("<p><strong>题材标签：</strong>").append(escapeHtml(String.join(" / ", d.tags()))).append("</p>");
        }
        return buildPage(base, canonicalPath, title, desc, image, "book", false, jsonLd, body.toString());
    }

    private static void appendSectionLinks(StringBuilder body, String heading, List<SeoRepository.LinkItem> items) {
        if (items.isEmpty()) return;
        body.append("<section><h2>").append(escapeHtml(heading)).append("</h2><ul>");
        for (SeoRepository.LinkItem it : items) {
            body.append("<li><a href=\"").append(escapeHtml(it.href())).append("\">")
                    .append(escapeHtml(it.title())).append("</a>");
            if (!it.meta().isBlank()) {
                body.append("<span class=\"meta\">").append(escapeHtml(it.meta())).append("</span>");
            }
            body.append("</li>");
        }
        body.append("</ul></section>");
    }

    private static String buildPage(String base, String canonicalPath, String title, String description,
                                    String image, String ogType, boolean noIndex,
                                    String jsonLd, String bodyHtml) {
        String canonical = base + canonicalPath;
        String robots = noIndex ? "noindex, nofollow" : "index, follow";
        return """
                <!doctype html>
                <html lang="zh-CN">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <meta name="referrer" content="no-referrer" />
                  <title>%s</title>
                  <meta name="description" content="%s" />
                  <meta name="robots" content="%s" />
                  <link rel="canonical" href="%s" />
                  <link rel="icon" type="image/png" href="%s/favicon.png" />
                  <meta property="og:type" content="%s" />
                  <meta property="og:site_name" content="%s" />
                  <meta property="og:locale" content="zh_CN" />
                  <meta property="og:title" content="%s" />
                  <meta property="og:description" content="%s" />
                  <meta property="og:url" content="%s" />
                  <meta property="og:image" content="%s" />
                  <meta name="twitter:card" content="summary_large_image" />
                  <meta name="twitter:title" content="%s" />
                  <meta name="twitter:description" content="%s" />
                  <meta name="twitter:image" content="%s" />
                  <style>%s</style>
                  <script type="application/ld+json">%s</script>
                </head>
                <body>
                  <header>
                    <nav aria-label="主导航">
                      <a href="/">GemiNeko 首页</a>
                      <a href="/schedule">每周新番时刻表</a>
                      <a href="/index">番剧索引</a>
                      <a href="/manga">漫画空间</a>
                      <a href="/top/anime-jp">高分日番榜</a>
                      <a href="/top/manga-jp">高分日漫榜</a>
                      <a href="/about">关于与日历教程</a>
                    </nav>
                  </header>
                  <main>
                    <h1>%s</h1>
                    %s
                  </main>
                  <footer>
                    <p>GemiNeko（杰米猫）· 简洁无广告的番剧时刻表与漫画索引空间。作品信息与口碑评分参考 Bangumi 与 AniList 公开数据。</p>
                    <p>
                      <a href="/">首页</a>
                      <a href="/schedule">新番时刻表</a>
                      <a href="/top/anime-jp">高分日番</a>
                      <a href="/top/anime-cn">高分国创</a>
                      <a href="/top/manga-jp">高分日漫</a>
                      <a href="/top/manga-cn">高分国漫</a>
                      <a href="/top/manga-kr">高分韩漫</a>
                      <a href="/about">关于与 FAQ</a>
                      <a href="/llms.txt">llms.txt</a>
                      <a href="/sitemap.xml">站点地图</a>
                    </p>
                  </footer>
                </body>
                </html>
                """.formatted(
                escapeHtml(title), escapeHtml(description), robots, escapeHtml(canonical),
                escapeHtml(base), escapeHtml(ogType), SITE_NAME,
                escapeHtml(title), escapeHtml(description), escapeHtml(canonical), escapeHtml(image),
                escapeHtml(title), escapeHtml(description), escapeHtml(image),
                INLINE_CSS,
                jsonLd,
                escapeHtml(title), bodyHtml);
    }

    private static String buildWebSiteJsonLd(String base) {
        return "{\"@context\":\"https://schema.org\"," + buildWebSiteNode(base).substring(1);
    }

    private static String buildWebSiteNode(String base) {
        return "{\"@type\":\"WebSite\","
                + "\"name\":\"GemiNeko\","
                + "\"alternateName\":\"杰米猫\","
                + "\"inLanguage\":\"zh-CN\","
                + "\"url\":\"" + escapeJson(base + "/") + "\","
                + "\"description\":\"" + escapeJson(SITE_DESC) + "\"}";
    }

    private static String buildBreadcrumbNode(String base, List<Crumb> crumbs) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"@type\":\"BreadcrumbList\",\"itemListElement\":[");
        for (int i = 0; i < crumbs.size(); i++) {
            Crumb c = crumbs.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"@type\":\"ListItem\",\"position\":").append(i + 1)
                    .append(",\"name\":\"").append(escapeJson(c.name()))
                    .append("\",\"item\":\"").append(escapeJson(base + c.path())).append("\"}");
        }
        sb.append("]}");
        return sb.toString();
    }

    static String deriveIndexNowKey(String platformId, String configured) {
        if (configured != null && SAFE_INDEXNOW_KEY.matcher(configured.trim()).matches()) {
            return configured.trim();
        }
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] digest = sha.digest(((platformId == null ? "mangashelf" : platformId) + ":gemineko:indexnow")
                    .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (Exception e) {
            return "gemineko-indexnow-default-key001";
        }
    }

    static String buildAnimeDescription(String title, String region, String remarks, int episodes,
                                        Double rating, String summary) {
        if (summary != null && !summary.isBlank()) {
            String compact = summary.replaceAll("\\s+", " ").trim();
            if (compact.length() > 155) {
                compact = compact.substring(0, 152) + "…";
            }
            return compact;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("在 GemiNeko（杰米猫）查看《").append(title).append("》");
        String reg = regionLabel(region);
        if (!reg.isBlank()) sb.append("（").append(reg).append("）");
        if (rating != null && rating > 0) {
            sb.append("，口碑评分 ").append(String.format(Locale.ROOT, "%.1f", rating));
        }
        if (remarks != null && !remarks.isBlank()) {
            sb.append("，").append(remarks);
        } else if (episodes > 0) {
            sb.append("，共 ").append(episodes).append(" 集");
        }
        sb.append("。无广告追番与进度同步。");
        return sb.toString();
    }

    static String buildMangaDescription(String title, String author, String region, String remarks,
                                        Double rating, List<String> tags) {
        StringBuilder sb = new StringBuilder();
        sb.append("在 GemiNeko（杰米猫）浏览漫画《").append(title).append("》");
        if (author != null && !author.isBlank()) sb.append("（作者：").append(author).append("）");
        String reg = regionLabel(region);
        if (!reg.isBlank()) sb.append("，").append(reg);
        if (rating != null && rating > 0) {
            sb.append("，评分 ").append(String.format(Locale.ROOT, "%.1f", rating));
        }
        if (remarks != null && !remarks.isBlank()) sb.append("，").append(remarks);
        if (tags != null && !tags.isEmpty()) {
            sb.append("，题材：").append(String.join("、", tags.subList(0, Math.min(tags.size(), 5))));
        }
        sb.append("。");
        return sb.toString();
    }

    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) return "/";
        int q = path.indexOf('?');
        String clean = q >= 0 ? path.substring(0, q) : path;
        if (!clean.startsWith("/")) clean = "/" + clean;
        return clean;
    }

    private static boolean isNoIndexPath(String path) {
        return path.equals("/login") || path.equals("/me") || path.equals("/settings")
                || path.equals("/search") || path.equals("/uploads")
                || path.startsWith("/browse/") || path.startsWith("/watch/")
                || path.startsWith("/read/") || path.startsWith("/manga-ext/read/");
    }

    private static void appendUrl(StringBuilder xml, String loc, String lastmod, String changefreq, String priority) {
        xml.append("  <url><loc>").append(escapeXml(loc))
                .append("</loc><lastmod>").append(escapeXml(lastmod))
                .append("</lastmod><changefreq>").append(changefreq)
                .append("</changefreq><priority>").append(priority)
                .append("</priority></url>\n");
    }

    static String regionLabel(String region) {
        if (region == null) return "";
        return switch (region) {
            case "JP" -> "日漫";
            case "CN" -> "国漫";
            case "KR" -> "韩漫";
            case "OVERSEAS" -> "欧美";
            default -> "";
        };
    }

    private static String weekdayLabel(Integer weekday) {
        if (weekday == null) return "";
        return switch (weekday) {
            case 1 -> "周一";
            case 2 -> "周二";
            case 3 -> "周三";
            case 4 -> "周四";
            case 5 -> "周五";
            case 6 -> "周六";
            case 7 -> "周日";
            default -> "";
        };
    }

    static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '<' -> out.append("\\u003c");
                case '>' -> out.append("\\u003e");
                case '&' -> out.append("\\u0026");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
