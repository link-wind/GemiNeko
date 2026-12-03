package com.mangashelf.external.discovery;

import com.mangashelf.config.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Repository
public class CatalogLinkRepository {

    public record AnimeLink(UUID animeId, String title) {}

    public record MangaLink(String source, String mangaId, String title) {}

    public record ManagedMangaLink(String source, String mangaId, String title, String evidenceNote) {}

    private final JdbcTemplate jdbc;

    public CatalogLinkRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<AnimeLink> relatedAnime(String source, String mangaId) {
        return jdbc.query("""
                SELECT anime.id, anime.name
                  FROM manga_catalog_items manga
                  JOIN manga_anime_catalog_links link ON link.manga_catalog_item_id = manga.id
                  JOIN external_catalog_items anime ON anime.id = link.anime_catalog_item_id
                  JOIN external_sources origin ON origin.id = anime.source_id AND origin.enabled
                 WHERE manga.source = ? AND manga.source_item_id = ?
                 ORDER BY link.created_at, anime.id
                """, (rs, row) -> new AnimeLink(rs.getObject("id", UUID.class), rs.getString("name")),
                source, mangaId);
    }

    public List<MangaLink> relatedManga(UUID animeId) {
        requireAnime(animeId);
        return jdbc.query("""
                SELECT manga.source, manga.source_item_id, manga.name
                  FROM external_catalog_items anime
                  JOIN external_sources origin ON origin.id = anime.source_id AND origin.enabled
                  JOIN manga_anime_catalog_links link ON link.anime_catalog_item_id = anime.id
                  JOIN manga_catalog_items manga ON manga.id = link.manga_catalog_item_id
                 WHERE anime.id = ?
                 ORDER BY link.created_at, manga.id
                """, (rs, row) -> new MangaLink(rs.getString("source"), rs.getString("source_item_id"),
                rs.getString("name")), animeId);
    }

    public List<ManagedMangaLink> managedManga(UUID animeId) {
        requireAnime(animeId);
        return jdbc.query("""
                SELECT manga.source, manga.source_item_id, manga.name, link.evidence_note
                  FROM manga_anime_catalog_links link
                  JOIN manga_catalog_items manga ON manga.id = link.manga_catalog_item_id
                 WHERE link.anime_catalog_item_id = ?
                 ORDER BY link.created_at, manga.id
                """, (rs, row) -> new ManagedMangaLink(rs.getString("source"), rs.getString("source_item_id"),
                rs.getString("name"), rs.getString("evidence_note")), animeId);
    }

    @Transactional
    public void register(UUID animeId, String source, String mangaId, String evidence, UUID actorId) {
        UUID mangaCatalogId = lockEndpoints(animeId, source, mangaId);
        jdbc.update("""
                INSERT INTO manga_anime_catalog_links
                    (manga_catalog_item_id, anime_catalog_item_id, evidence_note, created_by)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (manga_catalog_item_id, anime_catalog_item_id) DO NOTHING
                """, mangaCatalogId, animeId, evidence, actorId);
    }

    @Transactional
    public void remove(UUID animeId, String source, String mangaId) {
        UUID mangaCatalogId = lockEndpoints(animeId, source, mangaId);
        jdbc.update("""
                DELETE FROM manga_anime_catalog_links
                 WHERE manga_catalog_item_id = ? AND anime_catalog_item_id = ?
                """, mangaCatalogId, animeId);
    }

    private UUID lockEndpoints(UUID animeId, String source, String mangaId) {
        return jdbc.query("""
                SELECT manga.id
                  FROM manga_catalog_items manga
                  CROSS JOIN external_catalog_items anime
                 WHERE manga.source = ? AND manga.source_item_id = ? AND anime.id = ?
                 FOR KEY SHARE OF manga, anime
                """, (rs, row) -> rs.getObject("id", UUID.class), source, mangaId, animeId)
                .stream().findFirst()
                .orElseThrow(() -> new ApiException(404, "ITEM_NOT_FOUND", "漫画或番剧目录条目不存在。"));
    }

    private void requireAnime(UUID animeId) {
        boolean exists = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM external_catalog_items WHERE id = ?)", Boolean.class, animeId));
        if (!exists) {
            throw new ApiException(404, "ITEM_NOT_FOUND", "目录条目不存在。");
        }
    }
}
