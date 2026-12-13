package com.mangashelf.seo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/** SEO/GEO 公开只读聚合查询仓储（与渲染及 HTTP 控制层解耦）。 */
@Repository
public class SeoRepository {

    public record SitemapRow(String path, Instant updatedAt) {}
    public record LinkItem(String href, String title, String meta) {}
    public record CalendarPreviewRow(String name, Double rating, Integer weekday, String catalogId) {}
    public record AnimeDetail(String title, String origName, String remarks, String region,
                              int episodes, Long subjectId, Double rating, int ratingCount,
                              String summary, List<String> tags) {}
    public record MangaDetail(String source, String sourceItemId, String title, String author,
                              String remarks, String region, Double rating, int ratingCount,
                              List<String> tags) {}

    private final JdbcTemplate jdbc;

    public SeoRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public SeoController.SeoStats queryStats() {
        Long anime = jdbc.queryForObject(
                "SELECT COUNT(*) FROM external_catalog_items WHERE category_id IN (29, 30, 31, 32, 33)", Long.class);
        Long manga = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT COALESCE(NULLIF(title_key, ''), source || ':' || source_item_id)) FROM manga_catalog_items",
                Long.class);
        Long cal = jdbc.queryForObject("SELECT COUNT(*) FROM bangumi_subjects WHERE in_calendar = true", Long.class);
        return new SeoController.SeoStats(anime == null ? 0 : anime, manga == null ? 0 : manga, cal == null ? 0 : cal);
    }

    public List<SeoController.RankingEntry> queryRankingEntries(String kind, String region, int limit) {
        if ("anime".equals(kind)) {
            return jdbc.query("""
                    SELECT e.id::text AS id,
                           COALESCE(NULLIF(b.name_cn, ''), e.name) AS title,
                           COALESCE(b.name, '') AS orig_name,
                           e.bangumi_subject_id,
                           e.region,
                           e.remarks,
                           COALESCE(e.external_rating, b.rating) AS score,
                           GREATEST(e.external_rating_count, COALESCE(b.rating_count, 0)) AS votes,
                           e.tags
                      FROM external_catalog_items e
                      LEFT JOIN bangumi_subjects b ON b.subject_id = e.bangumi_subject_id
                     WHERE e.category_id IN (29, 30, 31, 32, 33)
                       AND e.region = ?
                       AND COALESCE(e.external_rating, b.rating) BETWEEN 1 AND 10
                       AND GREATEST(e.external_rating_count, COALESCE(b.rating_count, 0)) > 0
                     ORDER BY e.bayesian_rating DESC NULLS LAST, e.recommend_score DESC, e.id DESC
                     LIMIT ?
                    """, (rs, i) -> {
                String id = rs.getString("id");
                Long sid = rs.getObject("bangumi_subject_id") == null ? null : rs.getLong("bangumi_subject_id");
                String cover = sid != null ? "/api/v1/bangumi-covers/" + sid + "?size=large" : "/api/v1/catalog-covers/" + id;
                Double score = rs.getObject("score") == null ? null : rs.getDouble("score");
                return new SeoController.RankingEntry(
                        i + 1, id, rs.getString("title"), rs.getString("orig_name"),
                        cover, "/catalog/" + id, rs.getString("region"),
                        score, rs.getInt("votes"), rs.getString("remarks"),
                        readStringArray(rs.getArray("tags")));
            }, region, limit);
        }

        return jdbc.query("""
                WITH dedup AS (
                    SELECT DISTINCT ON (COALESCE(NULLIF(title_key, ''), source || ':' || source_item_id))
                           source, source_item_id, name, alt_title, cover_url, region, remarks,
                           rating, rating_count, bayesian_rating, recommend_score, tags, synced_at
                      FROM manga_catalog_items
                     WHERE region = ?
                       AND region_confidence >= 20
                       AND rating BETWEEN 1 AND 10
                       AND rating_count > 0
                     ORDER BY COALESCE(NULLIF(title_key, ''), source || ':' || source_item_id),
                              CASE source WHEN 'copymanga' THEN 0 WHEN 'tencent' THEN 1 WHEN 'bilibili' THEN 2 ELSE 3 END,
                              synced_at DESC
                )
                SELECT source, source_item_id, name, alt_title, cover_url, region, remarks,
                       rating, rating_count, tags
                  FROM dedup
                 ORDER BY bayesian_rating DESC NULLS LAST, recommend_score DESC, synced_at DESC
                 LIMIT ?
                """, (rs, i) -> {
            String src = rs.getString("source");
            String itemId = rs.getString("source_item_id");
            String href = "/manga-ext/" + encodePathSegment(itemId) + "?source=" + encodeQueryValue(src);
            Double score = rs.getObject("rating") == null ? null : rs.getDouble("rating");
            return new SeoController.RankingEntry(
                    i + 1, src + ":" + itemId, rs.getString("name"), rs.getString("alt_title"),
                    rs.getString("cover_url"), href, rs.getString("region"),
                    score, rs.getInt("rating_count"), rs.getString("remarks"),
                    readStringArray(rs.getArray("tags")));
        }, region, limit);
    }

    public List<CalendarPreviewRow> queryCalendarPreview(int limit) {
        return jdbc.query("""
                SELECT COALESCE(NULLIF(b.name_cn, ''), b.name) AS title,
                       b.rating,
                       b.air_weekday,
                       (SELECT e.id::text FROM external_catalog_items e
                         WHERE e.bangumi_subject_id = b.subject_id
                         ORDER BY e.episode_count DESC LIMIT 1) AS catalog_id
                  FROM bangumi_subjects b
                 WHERE b.in_calendar = true
                 ORDER BY b.air_weekday ASC NULLS LAST, b.rating DESC NULLS LAST
                 LIMIT ?
                """, (rs, i) -> new CalendarPreviewRow(
                rs.getString("title"),
                rs.getObject("rating") == null ? null : rs.getDouble("rating"),
                rs.getObject("air_weekday") == null ? null : rs.getInt("air_weekday"),
                rs.getString("catalog_id")), limit);
    }

    public List<LinkItem> queryTopAnimeLinks(int limit) {
        return jdbc.query("""
                SELECT e.id::text AS id,
                       COALESCE(NULLIF(b.name_cn, ''), e.name) AS title,
                       e.region,
                       e.remarks,
                       COALESCE(e.external_rating, b.rating) AS score
                  FROM external_catalog_items e
                  LEFT JOIN bangumi_subjects b ON b.subject_id = e.bangumi_subject_id
                 WHERE e.category_id IN (29, 30, 31, 32, 33)
                 ORDER BY e.region_rank ASC, e.recommend_score DESC, e.id DESC
                 LIMIT ?
                """, (rs, i) -> toAnimeLink(
                rs.getString("id"), rs.getString("title"), rs.getString("region"),
                rs.getString("remarks"), rs.getObject("score") == null ? null : rs.getDouble("score")), limit);
    }

    public List<LinkItem> queryTopAnimeLinksByRegion(String region, int limit) {
        return jdbc.query("""
                SELECT e.id::text AS id,
                       COALESCE(NULLIF(b.name_cn, ''), e.name) AS title,
                       e.region,
                       e.remarks,
                       COALESCE(e.external_rating, b.rating) AS score
                  FROM external_catalog_items e
                  LEFT JOIN bangumi_subjects b ON b.subject_id = e.bangumi_subject_id
                 WHERE e.category_id IN (29, 30, 31, 32, 33)
                   AND e.region = ?
                       AND COALESCE(e.external_rating, b.rating) BETWEEN 1 AND 10
                       AND GREATEST(e.external_rating_count, COALESCE(b.rating_count, 0)) > 0
                 ORDER BY e.bayesian_rating DESC NULLS LAST, e.recommend_score DESC, e.id DESC
                 LIMIT ?
                """, (rs, i) -> toAnimeLink(
                rs.getString("id"), rs.getString("title"), rs.getString("region"),
                rs.getString("remarks"), rs.getObject("score") == null ? null : rs.getDouble("score")), region, limit);
    }

    public List<LinkItem> queryTopMangaLinks(int limit) {
        return jdbc.query("""
                WITH dedup AS (
                    SELECT DISTINCT ON (COALESCE(NULLIF(title_key, ''), source || ':' || source_item_id))
                           source, source_item_id, name, region, remarks, rating, region_rank, recommend_score, synced_at
                      FROM manga_catalog_items
                     ORDER BY COALESCE(NULLIF(title_key, ''), source || ':' || source_item_id),
                              CASE source WHEN 'copymanga' THEN 0 WHEN 'tencent' THEN 1 WHEN 'bilibili' THEN 2 ELSE 3 END,
                              synced_at DESC
                )
                SELECT source, source_item_id, name, region, remarks, rating
                  FROM dedup
                 ORDER BY region_rank ASC, recommend_score DESC, synced_at DESC
                 LIMIT ?
                """, (rs, i) -> toMangaLink(
                rs.getString("source"), rs.getString("source_item_id"), rs.getString("name"),
                rs.getString("region"), rs.getString("remarks"),
                rs.getObject("rating") == null ? null : rs.getDouble("rating")), limit);
    }

    public List<LinkItem> queryTopMangaLinksByRegion(String region, int limit) {
        return jdbc.query("""
                WITH dedup AS (
                    SELECT DISTINCT ON (COALESCE(NULLIF(title_key, ''), source || ':' || source_item_id))
                           source, source_item_id, name, region, remarks, rating, bayesian_rating, recommend_score, synced_at
                      FROM manga_catalog_items
                     WHERE region = ?
                       AND region_confidence >= 20
                       AND rating BETWEEN 1 AND 10
                       AND rating_count > 0
                     ORDER BY COALESCE(NULLIF(title_key, ''), source || ':' || source_item_id),
                              CASE source WHEN 'copymanga' THEN 0 WHEN 'tencent' THEN 1 WHEN 'bilibili' THEN 2 ELSE 3 END,
                              synced_at DESC
                )
                SELECT source, source_item_id, name, region, remarks, rating
                  FROM dedup
                 ORDER BY bayesian_rating DESC NULLS LAST, recommend_score DESC, synced_at DESC
                 LIMIT ?
                """, (rs, i) -> toMangaLink(
                rs.getString("source"), rs.getString("source_item_id"), rs.getString("name"),
                rs.getString("region"), rs.getString("remarks"),
                rs.getObject("rating") == null ? null : rs.getDouble("rating")), region, limit);
    }

    public List<SitemapRow> listSitemapAnimeRows() {
        return jdbc.query("""
                SELECT id::text AS loc_id,
                       COALESCE(resource_updated_at, synced_at) AS updated_at
                  FROM external_catalog_items
                 WHERE category_id IN (29, 30, 31, 32, 33)
                 ORDER BY region_rank ASC, recommend_score DESC, id DESC
                 LIMIT 1000
                """, (rs, i) -> new SitemapRow(
                "/catalog/" + rs.getString("loc_id"),
                rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toInstant()));
    }

    public List<SitemapRow> listSitemapMangaRows() {
        return jdbc.query("""
                WITH dedup AS (
                    SELECT DISTINCT ON (COALESCE(NULLIF(title_key, ''), source || ':' || source_item_id))
                           source, source_item_id, synced_at, region_rank, recommend_score
                      FROM manga_catalog_items
                     ORDER BY COALESCE(NULLIF(title_key, ''), source || ':' || source_item_id),
                              CASE source WHEN 'copymanga' THEN 0 WHEN 'tencent' THEN 1 WHEN 'bilibili' THEN 2 ELSE 3 END,
                              synced_at DESC
                )
                SELECT source, source_item_id, synced_at
                  FROM dedup
                 ORDER BY region_rank ASC, recommend_score DESC, synced_at DESC
                 LIMIT 1000
                """, (rs, i) -> new SitemapRow(
                "/manga-ext/" + encodePathSegment(rs.getString("source_item_id"))
                        + "?source=" + encodeQueryValue(rs.getString("source")),
                rs.getTimestamp("synced_at") == null ? null : rs.getTimestamp("synced_at").toInstant()));
    }

    public Optional<AnimeDetail> findAnimeDetail(UUID id) {
        return jdbc.query("""
                SELECT COALESCE(NULLIF(b.name_cn, ''), e.name) AS title,
                       COALESCE(b.name, '') AS orig_name,
                       e.remarks,
                       e.region,
                       e.episode_count,
                       e.bangumi_subject_id,
                       COALESCE(e.external_rating, b.rating) AS score,
                       GREATEST(e.external_rating_count, COALESCE(b.rating_count, 0)) AS votes,
                       COALESCE(NULLIF(btrim(b.summary), ''), e.source_summary) AS summary,
                       e.tags
                  FROM external_catalog_items e
                  LEFT JOIN bangumi_subjects b ON b.subject_id = e.bangumi_subject_id
                 WHERE e.id = ?
                 LIMIT 1
                """, (rs, i) -> new AnimeDetail(
                rs.getString("title"),
                rs.getString("orig_name"),
                rs.getString("remarks"),
                rs.getString("region"),
                rs.getInt("episode_count"),
                rs.getObject("bangumi_subject_id") == null ? null : rs.getLong("bangumi_subject_id"),
                rs.getObject("score") == null ? null : rs.getDouble("score"),
                rs.getInt("votes"),
                rs.getString("summary"),
                readStringArray(rs.getArray("tags"))), id).stream().findFirst();
    }

    public Optional<MangaDetail> findMangaDetail(String mangaId, String source) {
        if (source != null && !source.isBlank()) {
            return jdbc.query("""
                    SELECT source, source_item_id, name, alt_title, remarks, region, rating, rating_count, tags
                      FROM manga_catalog_items
                     WHERE source = ? AND source_item_id = ?
                     LIMIT 1
                    """, (rs, i) -> new MangaDetail(
                    rs.getString("source"), rs.getString("source_item_id"), rs.getString("name"),
                    rs.getString("alt_title"), rs.getString("remarks"), rs.getString("region"),
                    rs.getObject("rating") == null ? null : rs.getDouble("rating"),
                    rs.getInt("rating_count"), readStringArray(rs.getArray("tags"))), source, mangaId)
                    .stream().findFirst();
        }
        return jdbc.query("""
                SELECT source, source_item_id, name, alt_title, remarks, region, rating, rating_count, tags
                  FROM manga_catalog_items
                 WHERE source_item_id = ?
                 ORDER BY CASE source WHEN 'copymanga' THEN 0 WHEN 'tencent' THEN 1 WHEN 'bilibili' THEN 2 ELSE 3 END,
                          synced_at DESC
                 LIMIT 1
                """, (rs, i) -> new MangaDetail(
                rs.getString("source"), rs.getString("source_item_id"), rs.getString("name"),
                rs.getString("alt_title"), rs.getString("remarks"), rs.getString("region"),
                rs.getObject("rating") == null ? null : rs.getDouble("rating"),
                rs.getInt("rating_count"), readStringArray(rs.getArray("tags"))), mangaId)
                .stream().findFirst();
    }

    private static LinkItem toAnimeLink(String id, String title, String region, String remarks, Double score) {
        List<String> bits = new ArrayList<>();
        String reg = SeoRenderService.regionLabel(region);
        if (!reg.isBlank()) bits.add(reg);
        if (score != null && score > 0) bits.add(String.format(Locale.ROOT, "★%.1f", score));
        if (remarks != null && !remarks.isBlank()) bits.add(remarks);
        return new LinkItem("/catalog/" + id, title, String.join(" · ", bits));
    }

    private static LinkItem toMangaLink(String source, String itemId, String name, String region, String remarks, Double rating) {
        List<String> bits = new ArrayList<>();
        String reg = SeoRenderService.regionLabel(region);
        if (!reg.isBlank()) bits.add(reg);
        if (rating != null && rating > 0) bits.add(String.format(Locale.ROOT, "★%.1f", rating));
        if (remarks != null && !remarks.isBlank()) bits.add(remarks);
        String href = "/manga-ext/" + encodePathSegment(itemId) + "?source=" + encodeQueryValue(source);
        return new LinkItem(href, name, String.join(" · ", bits));
    }

    private static List<String> readStringArray(Array sqlArray) {
        if (sqlArray == null) return List.of();
        try {
            Object raw = sqlArray.getArray();
            if (raw instanceof String[] arr) {
                List<String> out = new ArrayList<>(arr.length);
                for (String s : arr) {
                    if (s != null && !s.isBlank()) out.add(s);
                }
                return out;
            }
        } catch (Exception ignored) {
        }
        return List.of();
    }

    static String encodePathSegment(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static String encodeQueryValue(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }
}
