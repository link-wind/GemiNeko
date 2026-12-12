package com.mangashelf.external.cinema;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 服务端影视观看进度仓储（cinema_watch_progress，单次 RETURNING 原子读写 + expectedVersion 乐观锁）。 */
@Repository
public class CinemaProgressRepository {

    public record ProgressSnapshot(
            String sourceKey,
            String vodId,
            String title,
            String coverUrl,
            int lineIndex,
            String lineName,
            int ordinal,
            String episodeLabel,
            long positionMs,
            Long durationMs,
            int version,
            Instant updatedAt) {
    }

    private final JdbcTemplate jdbc;

    public CinemaProgressRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 首次写入（version = 1）并原子返回快照；若已存在返回空，由上层触发 409 PROGRESS_CONFLICT。 */
    public Optional<ProgressSnapshot> insertFirstVersion(UUID userId,
                                                         String sourceKey,
                                                         String vodId,
                                                         String title,
                                                         String coverUrl,
                                                         int lineIndex,
                                                         String lineName,
                                                         int ordinal,
                                                         String episodeLabel,
                                                         long positionMs,
                                                         Long durationMs) {
        return jdbc.query("""
                INSERT INTO cinema_watch_progress
                    (user_id, source_key, vod_id, title, cover_url, line_index, line_name,
                     ordinal, episode_label, position_ms, duration_ms, version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                ON CONFLICT (user_id, source_key, vod_id) DO NOTHING
                RETURNING source_key, vod_id, title, cover_url, line_index, line_name,
                          ordinal, episode_label, position_ms, duration_ms, version, updated_at
                """, (rs, i) -> mapRow(rs),
                userId, sourceKey, vodId, title, coverUrl, lineIndex, lineName,
                ordinal, episodeLabel, positionMs, durationMs)
                .stream().findFirst();
    }

    /** 乐观锁更新指定版本号的进度并原子返回新快照；换集时允许清空旧集 duration_ms；版本不匹配时返回空。 */
    public Optional<ProgressSnapshot> updateVersioned(UUID userId,
                                                      String sourceKey,
                                                      String vodId,
                                                      int expectedVersion,
                                                      String title,
                                                      String coverUrl,
                                                      int lineIndex,
                                                      String lineName,
                                                      int ordinal,
                                                      String episodeLabel,
                                                      long positionMs,
                                                      Long durationMs) {
        return jdbc.query("""
                UPDATE cinema_watch_progress
                   SET title = ?,
                       cover_url = COALESCE(NULLIF(?, ''), cover_url),
                       line_index = ?,
                       line_name = COALESCE(NULLIF(?, ''), line_name),
                       ordinal = ?,
                       episode_label = COALESCE(NULLIF(?, ''), episode_label),
                       position_ms = ?,
                       duration_ms = CASE
                                         WHEN ordinal = ? THEN COALESCE(?, duration_ms)
                                         ELSE ?
                                     END,
                       version = version + 1,
                       updated_at = now()
                 WHERE user_id = ? AND source_key = ? AND vod_id = ? AND version = ?
                RETURNING source_key, vod_id, title, cover_url, line_index, line_name,
                          ordinal, episode_label, position_ms, duration_ms, version, updated_at
                """, (rs, i) -> mapRow(rs),
                title, coverUrl, lineIndex, lineName, ordinal, episodeLabel, positionMs,
                ordinal, durationMs, durationMs,
                userId, sourceKey, vodId, expectedVersion)
                .stream().findFirst();
    }

    public Optional<ProgressSnapshot> findSnapshot(UUID userId, String sourceKey, String vodId) {
        return jdbc.query("""
                SELECT source_key, vod_id, title, cover_url, line_index, line_name,
                       ordinal, episode_label, position_ms, duration_ms, version, updated_at
                  FROM cinema_watch_progress
                 WHERE user_id = ? AND source_key = ? AND vod_id = ?
                """, (rs, i) -> mapRow(rs), userId, sourceKey, vodId)
                .stream().findFirst();
    }

    public List<ProgressSnapshot> listRecent(UUID userId, int limit) {
        return jdbc.query("""
                SELECT source_key, vod_id, title, cover_url, line_index, line_name,
                       ordinal, episode_label, position_ms, duration_ms, version, updated_at
                  FROM cinema_watch_progress
                 WHERE user_id = ?
                 ORDER BY updated_at DESC
                 LIMIT ?
                """, (rs, i) -> mapRow(rs), userId, limit);
    }

    public void deleteItem(UUID userId, String sourceKey, String vodId) {
        jdbc.update("DELETE FROM cinema_watch_progress WHERE user_id = ? AND source_key = ? AND vod_id = ?",
                userId, sourceKey, vodId);
    }

    private static ProgressSnapshot mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        OffsetDateTime ts = rs.getObject("updated_at", OffsetDateTime.class);
        return new ProgressSnapshot(
                rs.getString("source_key"),
                rs.getString("vod_id"),
                rs.getString("title"),
                rs.getString("cover_url"),
                rs.getInt("line_index"),
                rs.getString("line_name"),
                rs.getInt("ordinal"),
                rs.getString("episode_label"),
                rs.getLong("position_ms"),
                rs.getObject("duration_ms", Long.class),
                rs.getInt("version"),
                ts == null ? null : ts.toInstant());
    }
}
