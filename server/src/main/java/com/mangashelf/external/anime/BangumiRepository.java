package com.mangashelf.external.anime;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Bangumi 条目元数据与目录关联持久化仓储（bangumi_subjects 主仓储）。 */
@Repository
public class BangumiRepository {

    public record SubjectNameRow(long id, String name, String nameCn) {}
    public record CatalogNameRow(UUID id, String name) {}

    /** 时刻表公共过滤条件：仅保留有明确播映时间、且非儿童向/动态漫画的正常番剧。 */
    private static final String SCHEDULE_CONTENT_FILTER = """
            AND COALESCE(b.air_time, '') <> ''
            AND COALESCE(b.media_type, '') <> '动态漫画'
            AND NOT (b.tags && ARRAY['子供向', '儿童', '幼儿', '少儿', '幼教', '早教', '低幼', '动态漫画', '动态漫'])
            AND NOT (COALESCE(NULLIF(b.name_cn, ''), b.name) ~ '(屁屁侦探|熊出没|喜羊羊|汪汪队|小猪佩奇|巧虎|宝宝巴士|奥特曼|超级飞侠|猪猪侠|贝乐虎|面包超人|托马斯|大耳朵图图|动态漫画)')
            """;

    private final JdbcTemplate jdbc;

    public BangumiRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void upsertSubject(BangumiService.Subject s, boolean inCalendar) {
        String[] tagArr = s.tags().toArray(new String[0]);
        jdbc.update("""
                INSERT INTO bangumi_subjects
                    (subject_id, name, name_cn, cover_url, rating, air_date, air_weekday, summary,
                     in_calendar, tags)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (subject_id) DO UPDATE SET
                    name = EXCLUDED.name,
                    name_cn = CASE WHEN EXCLUDED.name_cn <> '' THEN EXCLUDED.name_cn ELSE bangumi_subjects.name_cn END,
                    cover_url = CASE WHEN EXCLUDED.cover_url <> '' THEN EXCLUDED.cover_url ELSE bangumi_subjects.cover_url END,
                    rating = COALESCE(EXCLUDED.rating, bangumi_subjects.rating),
                    air_date = COALESCE(EXCLUDED.air_date, bangumi_subjects.air_date),
                    air_weekday = COALESCE(EXCLUDED.air_weekday, bangumi_subjects.air_weekday),
                    summary = CASE WHEN EXCLUDED.summary <> '' THEN EXCLUDED.summary ELSE bangumi_subjects.summary END,
                    in_calendar = (bangumi_subjects.in_calendar OR EXCLUDED.in_calendar),
                    tags = CASE WHEN cardinality(EXCLUDED.tags) > 0 THEN EXCLUDED.tags ELSE bangumi_subjects.tags END,
                    synced_at = now()
                """, s.subjectId(), s.name(), s.nameCn(), s.coverUrl(), s.rating(), s.airDate(),
                s.airWeekday(), s.summary(), inCalendar, tagArr);
    }

    public List<Long> findCalendarCoverWarmupSubjectIds() {
        return jdbc.query(
                "SELECT subject_id FROM bangumi_subjects WHERE in_calendar AND cover_url <> '' ORDER BY rating DESC NULLS LAST",
                (rs, i) -> rs.getLong(1));
    }

    public List<Long> findCalendarBannerWarmupSubjectIds() {
        return jdbc.query(
                "SELECT subject_id FROM bangumi_subjects WHERE in_calendar AND banner_url <> '' ORDER BY rating DESC NULLS LAST",
                (rs, i) -> rs.getLong(1));
    }

    public Optional<String> findBannerUrl(long subjectId) {
        return jdbc.query(
                "SELECT banner_url FROM bangumi_subjects WHERE subject_id = ? AND banner_url <> ''",
                (rs, i) -> rs.getString(1), subjectId).stream().findFirst();
    }

    public Optional<String> findCoverUrl(long subjectId) {
        return jdbc.query(
                "SELECT cover_url FROM bangumi_subjects WHERE subject_id = ? AND cover_url <> ''",
                (rs, i) -> rs.getString(1), subjectId).stream().findFirst();
    }

    public List<SubjectNameRow> findCalendarSubjectNames() {
        return jdbc.query(
                "SELECT subject_id, name, name_cn FROM bangumi_subjects WHERE in_calendar",
                (rs, i) -> new SubjectNameRow(rs.getLong(1), rs.getString(2), rs.getString(3)));
    }

    public void resetCatalogSubjectLinks() {
        jdbc.update("UPDATE external_catalog_items SET bangumi_subject_id = NULL");
    }

    public List<CatalogNameRow> findAllCatalogNames() {
        return jdbc.query(
                "SELECT id, name FROM external_catalog_items",
                (rs, i) -> new CatalogNameRow(rs.getObject("id", UUID.class), rs.getString("name")));
    }

    public void batchLinkCatalogSubjects(List<Object[]> updates) {
        if (!updates.isEmpty()) {
            jdbc.batchUpdate(
                    "UPDATE external_catalog_items SET bangumi_subject_id = ? WHERE id = ?", updates);
        }
    }

    public List<BangumiService.CalendarEntry> findCalendarEntries(String seasonKey) {
        String whereClause;
        Object[] args;
        if ("all".equalsIgnoreCase(seasonKey)) {
            whereClause = "WHERE b.air_weekday IS NOT NULL";
            args = new Object[0];
        } else {
            LocalDate[] range = BangumiTitleMatcher.parseSeasonRange(seasonKey);
            if (range != null) {
                whereClause = "WHERE b.air_date BETWEEN ? AND ? AND b.air_weekday IS NOT NULL";
                args = new Object[]{Date.valueOf(range[0]), Date.valueOf(range[1])};
            } else {
                whereClause = "WHERE b.in_calendar";
                args = new Object[0];
            }
        }
        String sql = """
                SELECT DISTINCT ON (b.subject_id)
                       b.subject_id, b.name, b.name_cn, b.cover_url, b.rating, b.air_weekday,
                       TRUE AS covered, c.id AS catalog_item_id, %s AS work_id, b.summary,
                       c.remarks, c.episode_count, c.category_name,
                       b.air_date, b.air_time, b.studio, b.media_type, b.banner_url
                FROM bangumi_subjects b
                JOIN external_catalog_items c ON c.bangumi_subject_id = b.subject_id
                """.formatted(ExternalCatalogRepository.publicWorkId("c.work_id")) + whereClause + "\n" + SCHEDULE_CONTENT_FILTER + """
                ORDER BY b.subject_id, c.episode_count DESC NULLS LAST
                """;
        List<BangumiService.CalendarEntry> out = jdbc.query(sql, rs -> {
            List<BangumiService.CalendarEntry> list = new ArrayList<>();
            while (rs.next()) {
                long sid = rs.getLong(1);
                var rating = rs.getBigDecimal(5);
                var airDateSql = rs.getDate(14);
                String rawBanner = rs.getString(18);
                String resolvedBanner = (rawBanner != null && !rawBanner.isBlank())
                        ? "/api/v1/bangumi-banners/" + sid : null;
                list.add(new BangumiService.CalendarEntry(
                        sid, rs.getString(2), rs.getString(3),
                        rs.getString(4), rating == null ? null : rating.doubleValue(),
                        (Integer) rs.getObject(6),
                        rs.getBoolean(7), rs.getString(8), rs.getString(9), rs.getString(10),
                        rs.getString(11), (Integer) rs.getObject(12), rs.getString(13),
                        airDateSql == null ? null : airDateSql.toLocalDate(),
                        rs.getString(15), rs.getString(16), rs.getString(17),
                        resolvedBanner));
            }
            return list;
        }, args);
        out.sort(Comparator
                .comparing((BangumiService.CalendarEntry e) -> e.airWeekday() == null ? 99 : e.airWeekday())
                .thenComparing(e -> e.rating() == null ? -1 : e.rating(), Comparator.reverseOrder()));
        return List.copyOf(out);
    }

    public List<BangumiService.SeasonOption> listCalendarQuarters() {
        return jdbc.query("""
                SELECT EXTRACT(YEAR FROM b.air_date)::int AS y,
                       CEIL(EXTRACT(MONTH FROM b.air_date) / 3.0)::int AS q
                  FROM bangumi_subjects b
                  JOIN external_catalog_items c ON c.bangumi_subject_id = b.subject_id
                 WHERE b.air_date IS NOT NULL AND b.air_weekday IS NOT NULL
                """ + SCHEDULE_CONTENT_FILTER + """
                 GROUP BY y, q
                 ORDER BY y DESC, q DESC
                 LIMIT 12
                """, (rs, i) -> {
            int y = rs.getInt(1);
            int q = rs.getInt(2);
            String name = switch (q) {
                case 1 -> "冬季新番";
                case 2 -> "春季新番";
                case 3 -> "夏季新番";
                default -> "秋季新番";
            };
            return new BangumiService.SeasonOption(y + "Q" + q, y + "年 " + name);
        });
    }

    public List<Long> findSubjectIdsToEnrich(int limit, boolean force) {
        String sql = force
                ? """
                  SELECT subject_id
                    FROM bangumi_subjects
                   ORDER BY in_calendar DESC, rating DESC NULLS LAST, subject_id DESC
                   LIMIT ?
                  """
                : """
                  SELECT subject_id
                    FROM bangumi_subjects
                   WHERE cardinality(tags) = 0 OR air_date IS NULL OR summary = '' OR media_type = ''
                   ORDER BY in_calendar DESC, rating DESC NULLS LAST, subject_id DESC
                   LIMIT ?
                  """;
        return jdbc.query(sql, (rs, i) -> rs.getLong(1), limit);
    }

    public void updateSubjectEnrichedMetadata(long subjectId, BangumiService.EnrichedDetail parsed) {
        String[] tagArr = parsed.tags().toArray(new String[0]);
        jdbc.update("""
                UPDATE bangumi_subjects
                   SET name_cn = CASE WHEN ? <> '' THEN ? ELSE name_cn END,
                       summary = CASE WHEN ? <> '' THEN ? ELSE summary END,
                       air_date = COALESCE(?, air_date),
                       rating = COALESCE(?, rating),
                       tags = CASE WHEN cardinality(?) > 0 THEN ? ELSE tags END,
                       air_time = COALESCE(?, air_time),
                       studio = CASE WHEN ? <> '' THEN ? ELSE studio END,
                       media_type = CASE WHEN ? <> '' THEN ? ELSE media_type END,
                       synced_at = now()
                 WHERE subject_id = ?
                """,
                parsed.nameCn(), parsed.nameCn(),
                parsed.summary(), parsed.summary(),
                parsed.airDate() == null ? null : Date.valueOf(parsed.airDate()),
                parsed.rating(),
                tagArr, tagArr,
                parsed.airTime(),
                parsed.studio(), parsed.studio(),
                parsed.mediaType(), parsed.mediaType(),
                subjectId);
    }

    public void updateSubjectBroadcastMeta(long subjectId, BangumiService.EnrichedDetail parsed) {
        jdbc.update("""
                UPDATE bangumi_subjects
                   SET air_time = COALESCE(?, air_time),
                       studio = CASE WHEN ? <> '' THEN ? ELSE studio END,
                       media_type = CASE WHEN ? <> '' THEN ? ELSE media_type END
                 WHERE subject_id = ?
                """, parsed.airTime(), parsed.studio(), parsed.studio(),
                parsed.mediaType(), parsed.mediaType(), subjectId);
    }

    public List<Long> findAllSubjectIds() {
        return jdbc.query("SELECT subject_id FROM bangumi_subjects", (rs, i) -> rs.getLong(1));
    }

    public void batchUpdateAirTimes(List<Object[]> batch) {
        if (!batch.isEmpty()) {
            jdbc.batchUpdate("UPDATE bangumi_subjects SET air_time = ? WHERE subject_id = ?", batch);
        }
    }

    public void updateCatalogHdCoverUrl(UUID itemId, String hdCoverUrl) {
        jdbc.update("UPDATE external_catalog_items SET hd_cover_url = ? WHERE id = ?", hdCoverUrl, itemId);
    }

    public List<SubjectNameRow> findSubjectsMissingBanner(int limit) {
        return jdbc.query("""
                SELECT subject_id, name, name_cn
                  FROM bangumi_subjects
                 WHERE banner_url = ''
                 ORDER BY in_calendar DESC, rating DESC NULLS LAST, subject_id DESC
                 LIMIT ?
                """, (rs, i) -> new SubjectNameRow(rs.getLong(1), rs.getString(2), rs.getString(3)), limit);
    }

    public void updateSubjectBannerUrl(long subjectId, String bannerUrl) {
        jdbc.update("UPDATE bangumi_subjects SET banner_url = ? WHERE subject_id = ?", bannerUrl, subjectId);
    }

    public List<CatalogNameRow> findCatalogItemsForHdEnrich(int limit) {
        return jdbc.query("""
                SELECT id, name
                  FROM external_catalog_items
                 WHERE bangumi_subject_id IS NULL
                   AND hd_cover_url = ''
                   AND name NOT LIKE '%动态漫%'
                   AND name NOT LIKE '%动态漫画%'
                 ORDER BY episode_count DESC, COALESCE(resource_updated_at, synced_at) DESC
                 LIMIT ?
                """, (rs, i) -> new CatalogNameRow(rs.getObject("id", UUID.class), rs.getString("name")), limit);
    }
}
