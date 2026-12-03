package com.mangashelf.library;

import com.mangashelf.library.NotificationService.NotificationItem;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Repository
class NotificationRepository {

    private static final String INSERT_NOTIFICATION = """
            INSERT INTO user_notifications
                (id, user_id, kind, target_type, target_id, title, summary, dedupe_key, source_event_id)
            """;

    private static final String DEDUPE = """
            ON CONFLICT (user_id, dedupe_key) DO NOTHING
            """;

    private static final String VISIBLE_WORK = """
            ((w.visibility = 'PUBLIC' AND w.status = 'PUBLISHED') OR w.owner_id = n.user_id)
            """;

    private static final String VISIBLE_NOTIFICATIONS = """
            FROM user_notifications n
            LEFT JOIN works w ON n.target_type = 'WORK' AND w.id = n.target_id
            WHERE n.user_id = ?
              AND (n.target_type <> 'WORK' OR (w.id IS NOT NULL AND %s))
            """.formatted(VISIBLE_WORK);

    private static final String VISIBLE_FOR_UPDATE = """
            AND (n.target_type <> 'WORK' OR EXISTS (
                SELECT 1 FROM works w WHERE w.id = n.target_id AND %s
            ))
            """.formatted(VISIBLE_WORK);

    private final JdbcTemplate jdbc;

    NotificationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    int fanOutCatalogEpisodeUpdated(UUID catalogItemId, int targetEpisodeCount, UUID sourceEventId) {
        if (targetEpisodeCount <= 0) {
            return 0;
        }
        // 1. 直接收藏公开目录条目的在追用户 → target_type = ANIME_CATALOG（保留其独立的公开目录订阅）
        int direct = jdbc.update(INSERT_NOTIFICATION + """
                SELECT gen_random_uuid(), f.user_id, 'CATALOG_EPISODE_UPDATED', 'ANIME_CATALOG', e.id,
                       e.name || ' 更新至第 ' || ? || ' 集',
                       CASE
                           WHEN e.episode_count = ? AND btrim(e.remarks) <> '' THEN btrim(e.remarks)
                           ELSE '更新至第 ' || ? || ' 集'
                       END,
                       'catalog:' || e.id || ':ep:' || ?, ?
                FROM external_catalog_items e
                JOIN favorites f ON f.catalog_item_id = e.id AND f.status = 'WATCHING'
                WHERE e.id = ?
                """ + DEDUPE,
                targetEpisodeCount, targetEpisodeCount, targetEpisodeCount, targetEpisodeCount,
                sourceEventId, catalogItemId);

        // 2. 仅收藏物化后作品的在追用户 → target_type = WORK（绑定作品实时可见性，作品撤回/转私有立即隐藏）
        int workOnly = jdbc.update(INSERT_NOTIFICATION + """
                SELECT gen_random_uuid(), f.user_id, 'CATALOG_EPISODE_UPDATED', 'WORK', w.id,
                       e.name || ' 更新至第 ' || ? || ' 集',
                       CASE
                           WHEN e.episode_count = ? AND btrim(e.remarks) <> '' THEN btrim(e.remarks)
                           ELSE '更新至第 ' || ? || ' 集'
                       END,
                       'catalog:' || e.id || ':ep:' || ?, ?
                FROM external_catalog_items e
                JOIN works w ON w.id = e.work_id
                JOIN favorites f ON f.work_id = w.id AND f.status = 'WATCHING'
                WHERE e.id = ?
                  AND ((w.visibility = 'PUBLIC' AND w.status = 'PUBLISHED') OR f.user_id = w.owner_id)
                  AND NOT EXISTS (
                      SELECT 1 FROM favorites fc
                       WHERE fc.user_id = f.user_id
                         AND fc.catalog_item_id = e.id
                         AND fc.status = 'WATCHING'
                  )
                """ + DEDUPE,
                targetEpisodeCount, targetEpisodeCount, targetEpisodeCount, targetEpisodeCount,
                sourceEventId, catalogItemId);

        return direct + workOnly;
    }

    int fanOutWorkChapterPublished(UUID workId, UUID chapterId, UUID sourceEventId) {
        if (chapterId == null) {
            return 0;
        }
        return jdbc.update(INSERT_NOTIFICATION + """
                SELECT gen_random_uuid(), f.user_id, 'WORK_CHAPTER_PUBLISHED', 'WORK', w.id,
                       w.title || ' 更新新章节',
                       COALESCE(NULLIF(btrim(c.title), ''), '第 ' || c.ordinal || ' 章'),
                       'work:' || w.id || ':chapter:' || c.id, ?
                FROM works w
                JOIN chapters c ON c.id = ? AND c.work_id = w.id AND c.current_revision_id IS NOT NULL
                JOIN favorites f ON f.work_id = w.id AND f.status = 'WATCHING'
                WHERE w.id = ? AND w.status = 'PUBLISHED'
                  AND (w.visibility = 'PUBLIC' OR f.user_id = w.owner_id)
                """ + DEDUPE, sourceEventId, chapterId, workId);
    }

    int fanOutWorkPublished(UUID workId, UUID sourceEventId) {
        return jdbc.update(INSERT_NOTIFICATION + """
                SELECT gen_random_uuid(), f.user_id, 'WORK_PUBLISHED', 'WORK', w.id,
                       w.title || ' 已发布', left(w.description, 300),
                       'work:' || w.id || ':published', ?
                FROM works w
                JOIN favorites f ON f.work_id = w.id AND f.status = 'WATCHING'
                WHERE w.id = ? AND w.status = 'PUBLISHED'
                  AND (w.visibility = 'PUBLIC' OR f.user_id = w.owner_id)
                """ + DEDUPE, sourceEventId, workId);
    }

    List<NotificationItem> listForUser(UUID userId, boolean unreadOnly, int limit) {
        return jdbc.query("""
                SELECT n.id, n.kind, n.target_type, n.target_id, n.title, n.summary, n.read_at, n.created_at
                """ + VISIBLE_NOTIFICATIONS
                + (unreadOnly ? " AND n.read_at IS NULL " : "")
                + " ORDER BY n.created_at DESC, n.id DESC LIMIT ?",
                (rs, i) -> {
                    var readAt = rs.getObject("read_at", OffsetDateTime.class);
                    return new NotificationItem(
                            rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("target_type"),
                            rs.getObject("target_id", UUID.class), rs.getString("title"), rs.getString("summary"),
                            readAt == null ? null : readAt.toInstant(),
                            rs.getObject("created_at", OffsetDateTime.class).toInstant());
                }, userId, limit);
    }

    long countUnread(UUID userId) {
        return jdbc.queryForObject("SELECT count(*) " + VISIBLE_NOTIFICATIONS + " AND n.read_at IS NULL",
                Long.class, userId);
    }

    boolean markRead(UUID userId, UUID notificationId) {
        return jdbc.update("""
                UPDATE user_notifications n SET read_at = COALESCE(n.read_at, now())
                WHERE n.id = ? AND n.user_id = ?
                """ + VISIBLE_FOR_UPDATE, notificationId, userId) > 0;
    }

    int markAllRead(UUID userId) {
        return jdbc.update("""
                UPDATE user_notifications n SET read_at = now()
                WHERE n.user_id = ? AND n.read_at IS NULL
                """ + VISIBLE_FOR_UPDATE, userId);
    }
}
