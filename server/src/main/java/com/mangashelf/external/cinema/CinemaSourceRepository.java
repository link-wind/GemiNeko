package com.mangashelf.external.cinema;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** cinema_sources 显式 SQL 仓储。 */
@Repository
public class CinemaSourceRepository {

    private static final String SELECT_COLS = """
            SELECT id, source_key, name, api_url, detail_url, is_adult, enabled, priority,
                   last_checked_at, last_status, last_latency_ms, last_error, created_at, updated_at
            FROM cinema_sources
            """;

    private static final RowMapper<CinemaSource> MAPPER = (rs, i) -> {
        Timestamp checkedAt = rs.getTimestamp("last_checked_at");
        Integer latency = rs.getObject("last_latency_ms", Integer.class);
        return new CinemaSource(
                rs.getObject("id", UUID.class),
                rs.getString("source_key"),
                rs.getString("name"),
                rs.getString("api_url"),
                rs.getString("detail_url"),
                rs.getBoolean("is_adult"),
                rs.getBoolean("enabled"),
                rs.getInt("priority"),
                checkedAt != null ? checkedAt.toInstant() : null,
                rs.getString("last_status"),
                latency,
                rs.getString("last_error"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()
        );
    };

    private final JdbcTemplate jdbc;

    public CinemaSourceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<CinemaSource> findAll() {
        return jdbc.query(SELECT_COLS + " ORDER BY priority ASC, created_at ASC, source_key ASC", MAPPER);
    }

    public List<CinemaSource> findEnabled(boolean includeAdult) {
        if (includeAdult) {
            return jdbc.query(
                    SELECT_COLS + " WHERE enabled = true ORDER BY priority ASC, created_at ASC, source_key ASC",
                    MAPPER);
        }
        return jdbc.query(
                SELECT_COLS + " WHERE enabled = true AND is_adult = false ORDER BY priority ASC, created_at ASC, source_key ASC",
                MAPPER);
    }

    public int countEnabled(boolean includeAdult) {
        String sql = includeAdult
                ? "SELECT COUNT(*) FROM cinema_sources WHERE enabled = true"
                : "SELECT COUNT(*) FROM cinema_sources WHERE enabled = true AND is_adult = false";
        Integer count = jdbc.queryForObject(sql, Integer.class);
        return count != null ? count : 0;
    }

    public Optional<CinemaSource> findById(UUID id) {
        return jdbc.query(SELECT_COLS + " WHERE id = ?", MAPPER, id).stream().findFirst();
    }

    public Optional<CinemaSource> findBySourceKey(String sourceKey) {
        return jdbc.query(SELECT_COLS + " WHERE source_key = ?", MAPPER, sourceKey).stream().findFirst();
    }

    public CinemaSource insert(String sourceKey, String name, String apiUrl, String detailUrl,
                               boolean isAdult, boolean enabled, int priority) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO cinema_sources
                    (id, source_key, name, api_url, detail_url, is_adult, enabled, priority)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, sourceKey, name, apiUrl, detailUrl == null ? "" : detailUrl, isAdult, enabled, priority);
        return findById(id).orElseThrow();
    }

    public Optional<CinemaSource> update(UUID id, String sourceKey, String name, String apiUrl, String detailUrl,
                                         boolean isAdult, boolean enabled, int priority, boolean resetHealth) {
        int rows = resetHealth
                ? jdbc.update("""
                        UPDATE cinema_sources
                        SET source_key = ?, name = ?, api_url = ?, detail_url = ?,
                            is_adult = ?, enabled = ?, priority = ?,
                            last_checked_at = NULL, last_status = 'UNKNOWN', last_latency_ms = NULL, last_error = '',
                            updated_at = now()
                        WHERE id = ?
                        """,
                        sourceKey, name, apiUrl, detailUrl == null ? "" : detailUrl, isAdult, enabled, priority, id)
                : jdbc.update("""
                        UPDATE cinema_sources
                        SET source_key = ?, name = ?, api_url = ?, detail_url = ?,
                            is_adult = ?, enabled = ?, priority = ?, updated_at = now()
                        WHERE id = ?
                        """,
                        sourceKey, name, apiUrl, detailUrl == null ? "" : detailUrl, isAdult, enabled, priority, id);
        return rows > 0 ? findById(id) : Optional.empty();
    }

    public boolean deleteById(UUID id) {
        return jdbc.update("DELETE FROM cinema_sources WHERE id = ?", id) > 0;
    }

    public int deleteAll() {
        return jdbc.update("DELETE FROM cinema_sources");
    }

    public int deleteBySourceKeysNotIn(Collection<String> keepKeys) {
        if (keepKeys == null || keepKeys.isEmpty()) {
            return deleteAll();
        }
        String placeholders = String.join(",", keepKeys.stream().map(k -> "?").toList());
        return jdbc.update(
                "DELETE FROM cinema_sources WHERE source_key NOT IN (" + placeholders + ")",
                keepKeys.toArray());
    }

    public void updateHealth(UUID id, Instant checkedAt, String status, Integer latencyMs, String error) {
        jdbc.update("""
                UPDATE cinema_sources
                SET last_checked_at = ?, last_status = ?, last_latency_ms = ?, last_error = ?, updated_at = now()
                WHERE id = ?
                """,
                Timestamp.from(checkedAt),
                status,
                latencyMs,
                error == null ? "" : error,
                id);
    }
}
