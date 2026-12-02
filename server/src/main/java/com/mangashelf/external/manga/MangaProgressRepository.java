package com.mangashelf.external.manga;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 外部漫画阅读进度持久化（external_manga_progress 及目录封面回退查询）。 */
@Repository
public class MangaProgressRepository {

    private final JdbcTemplate jdbc;

    public MangaProgressRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 首次写入（version = 1）；并发冲突时返回空。 */
    public Optional<Integer> insertFirstVersion(UUID userId, String source, String mangaId,
                                                String chapterId, String chapterLabel,
                                                int page, Integer totalPages,
                                                String title, String coverUrl) {
        return jdbc.query("""
                INSERT INTO external_manga_progress
                    (user_id, source, manga_id, chapter_id, chapter_label, page, total_pages,
                     title, cover_url, version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                ON CONFLICT (user_id, source, manga_id) DO NOTHING
                RETURNING version
                """, (rs, i) -> rs.getInt(1),
                userId, source, mangaId, chapterId, chapterLabel, page, totalPages, title, coverUrl)
                .stream().findFirst();
    }

    /** 乐观锁更新指定版本号的进度；版本不匹配时返回空。 */
    public Optional<Integer> updateVersioned(UUID userId, String source, String mangaId,
                                             int expectedVersion, String chapterId, String chapterLabel,
                                             int page, Integer totalPages,
                                             String title, String coverUrl) {
        return jdbc.query("""
                UPDATE external_manga_progress
                   SET chapter_id = ?,
                       chapter_label = COALESCE(NULLIF(?, ''), chapter_label),
                       page = ?,
                       total_pages = ?,
                       title = ?,
                       cover_url = COALESCE(NULLIF(?, ''), cover_url),
                       version = version + 1,
                       updated_at = now()
                 WHERE user_id = ? AND source = ? AND manga_id = ? AND version = ?
                RETURNING version
                """, (rs, i) -> rs.getInt(1),
                chapterId, chapterLabel, page, totalPages, title, coverUrl,
                userId, source, mangaId, expectedVersion)
                .stream().findFirst();
    }

    public Optional<MangaProgressController.ProgressSnapshot> findSnapshot(
            UUID userId, String source, String mangaId) {
        return jdbc.query("""
                SELECT source, manga_id, chapter_id, chapter_label, page, total_pages,
                       title, cover_url, version, updated_at
                  FROM external_manga_progress
                 WHERE user_id = ? AND source = ? AND manga_id = ?
                """, (rs, i) -> new MangaProgressController.ProgressSnapshot(
                rs.getString("source"), rs.getString("manga_id"),
                rs.getString("chapter_id"), rs.getString("chapter_label"), rs.getInt("page"),
                (Integer) rs.getObject("total_pages"), rs.getString("title"),
                rs.getString("cover_url"), rs.getInt("version"),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant()),
                userId, source, mangaId).stream().findFirst();
    }

    public List<MangaProgressController.ProgressRow> listRecent(UUID userId, int limit) {
        return jdbc.query("""
                SELECT p.source, p.manga_id, p.chapter_id, p.chapter_label, p.page, p.total_pages,
                       p.title,
                       COALESCE(
                           NULLIF(p.cover_url, ''),
                           NULLIF(mc.cover_url, ''),
                           (SELECT NULLIF(mc2.cover_url, '')
                              FROM manga_catalog_items mc2
                             WHERE mc2.name = p.title AND mc2.cover_url <> ''
                             ORDER BY mc2.synced_at DESC LIMIT 1)
                       ) AS cover_url,
                       p.version, p.updated_at
                  FROM external_manga_progress p
                  LEFT JOIN manga_catalog_items mc
                    ON mc.source = p.source
                   AND mc.source_item_id = regexp_replace(p.manga_id, '^mc', '')
                 WHERE p.user_id = ?
                 ORDER BY p.updated_at DESC LIMIT ?
                """, (rs, i) -> new MangaProgressController.ProgressRow(
                rs.getString("source"), rs.getString("manga_id"),
                rs.getString("chapter_id"), rs.getString("chapter_label"),
                rs.getInt("page"), (Integer) rs.getObject("total_pages"),
                rs.getString("title"), rs.getString("cover_url"), rs.getInt("version"),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant()),
                userId, limit);
    }

    public String resolveCatalogCover(String source, String mangaId, String title) {
        List<String> found = jdbc.query("""
                SELECT cover_url
                  FROM manga_catalog_items
                 WHERE ((source = ? AND source_item_id = regexp_replace(?, '^mc', '')) OR name = ?)
                   AND cover_url <> ''
                 ORDER BY (source = ? AND source_item_id = regexp_replace(?, '^mc', '')) DESC, synced_at DESC
                 LIMIT 1
                """, (rs, i) -> rs.getString("cover_url"), source, mangaId, title, source, mangaId);
        return found.isEmpty() ? null : found.get(0);
    }
}
