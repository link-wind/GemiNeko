package com.mangashelf.retrieval;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 站内统一检索文档仓储（V28 search_documents）：
 * 字面和向量召回均在候选排序前核验权限，站内内容读取权威状态。
 */
@Repository
public class SearchDocumentRepository {

    private static final String EXCLUDE_TERM = "AND search_text NOT ILIKE ? ESCAPE '\\' ";

    public static final String TYPE_WORK = "WORK";
    public static final String TYPE_ANIMATION = "ANIMATION";
    public static final String TYPE_ANIME_CATALOG = "ANIME_CATALOG";
    public static final String TYPE_MANGA_CATALOG = "MANGA_CATALOG";

    private static final String DOCUMENT_ACCESS = """
            CASE doc_type
                WHEN 'WORK' THEN EXISTS (
                    SELECT 1 FROM works w
                     WHERE w.id = search_documents.target_id
                       AND (w.owner_id = ? OR (w.visibility = 'PUBLIC' AND w.status = 'PUBLISHED'))
                )
                WHEN 'ANIMATION' THEN EXISTS (
                    SELECT 1 FROM animations a
                     WHERE a.id = search_documents.target_id
                       AND (a.owner_id = ? OR (a.visibility = 'PUBLIC' AND a.status = 'PUBLISHED'))
                )
                ELSE is_public OR owner_id = ?
            END
            """;

    private final JdbcTemplate jdbc;

    public SearchDocumentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record DocumentUpsert(
            String docType,
            UUID targetId,
            UUID ownerId,
            boolean isPublic,
            String title,
            String altTitles,
            String body,
            String embeddingLiteral,
            String embeddingModel,
            String sourceLabel) {
    }

    public record Candidate(
            long id,
            String docType,
            UUID targetId,
            String title,
            String altTitles,
            String body,
            String sourceLabel,
            double score) {
    }

    /** 结构化检索结果的展示与跳转元数据（按最终命中主键批量富化，零表结构变更）。 */
    public record HitMetadata(
            String coverUrl,
            String remarks,
            Double rating,
            UUID workId,
            String source,
            String sourceItemId) {
        public static final HitMetadata EMPTY = new HitMetadata(null, null, null, null, null, null);
    }

    public void upsert(DocumentUpsert doc) {
        String safeTitle = doc.title() == null ? "" : doc.title().trim();
        String safeAlt = doc.altTitles() == null ? "" : doc.altTitles().trim();
        String safeBody = doc.body() == null ? "" : doc.body().trim();
        String searchText = buildSearchText(safeTitle, safeAlt, safeBody);
        jdbc.update("""
                INSERT INTO search_documents (
                    doc_type, target_id, owner_id, is_public,
                    title, alt_titles, body, search_text,
                    embedding, embedding_model, source_label, updated_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::vector, ?, ?, now())
                ON CONFLICT (doc_type, target_id) DO UPDATE SET
                    owner_id = EXCLUDED.owner_id,
                    is_public = EXCLUDED.is_public,
                    title = EXCLUDED.title,
                    alt_titles = EXCLUDED.alt_titles,
                    body = EXCLUDED.body,
                    search_text = EXCLUDED.search_text,
                    embedding = EXCLUDED.embedding,
                    embedding_model = EXCLUDED.embedding_model,
                    source_label = EXCLUDED.source_label,
                    updated_at = now()
                """,
                doc.docType(), doc.targetId(), doc.ownerId(), doc.isPublic(),
                safeTitle, safeAlt, safeBody, searchText,
                doc.embeddingLiteral(), doc.embeddingModel(),
                doc.sourceLabel() == null ? "" : doc.sourceLabel());
    }

    public int deleteByTarget(String docType, UUID targetId) {
        return jdbc.update("DELETE FROM search_documents WHERE doc_type = ? AND target_id = ?", docType, targetId);
    }

    public long countAll() {
        Long c = jdbc.queryForObject("SELECT COUNT(*) FROM search_documents", Long.class);
        return c == null ? 0L : c;
    }

    /**
     * 方案 A：pg_trgm 字面召回（授权前置过滤）。
     * 结合整串 trigram、word_similarity（解决长文档分母稀释）与多词拆分命中（解决空格分隔多关键词），
     * 复用既有 gin_trgm_ops 索引。
     */
    public List<Candidate> searchLexical(UUID viewerId, String query, String docTypeFilter, int limit,
                                         List<String> excludeTerms) {
        String q = query.trim();
        String likePattern = "%" + likeEscape(q) + "%";
        List<String> terms = splitQueryTerms(q);
        boolean hasType = docTypeFilter != null && !docTypeFilter.isBlank();

        StringBuilder scoreExpr = new StringBuilder("""
                (
                    GREATEST(similarity(title, ?), similarity(alt_titles, ?)) * 1.8
                  + word_similarity(?, search_text) * 1.4
                  + CASE WHEN title ILIKE ? ESCAPE '\\' THEN 0.70 ELSE 0.0 END
                  + CASE WHEN alt_titles ILIKE ? ESCAPE '\\' THEN 0.55 ELSE 0.0 END
                  + CASE WHEN body ILIKE ? ESCAPE '\\' THEN 0.30 ELSE 0.0 END
                """);
        StringBuilder matchClause = new StringBuilder("""
                (
                    search_text % ?
                 OR title % ?
                 OR ? <% search_text
                 OR search_text ILIKE ? ESCAPE '\\'
                """);

        List<Object> scoreArgs = new java.util.ArrayList<>();
        scoreArgs.add(q);
        scoreArgs.add(q);
        scoreArgs.add(q);
        scoreArgs.add(likePattern);
        scoreArgs.add(likePattern);
        scoreArgs.add(likePattern);

        List<Object> matchArgs = new java.util.ArrayList<>();
        matchArgs.add(q);
        matchArgs.add(q);
        matchArgs.add(q);
        matchArgs.add(likePattern);

        for (String term : terms) {
            String tLike = "%" + likeEscape(term) + "%";
            scoreExpr.append("""
                    + CASE WHEN title ILIKE ? ESCAPE '\\' THEN 0.38
                           WHEN alt_titles ILIKE ? ESCAPE '\\' THEN 0.30
                           WHEN body ILIKE ? ESCAPE '\\' THEN 0.22
                           ELSE 0.0 END
                    """);
            scoreArgs.add(tLike);
            scoreArgs.add(tLike);
            scoreArgs.add(tLike);

            matchClause.append(" OR search_text ILIKE ? ESCAPE '\\'");
            matchArgs.add(tLike);
            if (term.length() >= 3) {
                matchClause.append(" OR ? <% search_text");
                matchArgs.add(term);
            }
        }
        scoreExpr.append(")");
        matchClause.append(")");

        String sql = "SELECT id, doc_type, target_id, title, alt_titles, body, source_label, "
                + scoreExpr + " AS score "
                + "FROM search_documents "
                + "WHERE " + DOCUMENT_ACCESS
                + (hasType ? "AND doc_type = ? " : "")
                + EXCLUDE_TERM.repeat(excludeTerms.size())
                + "AND " + matchClause + " "
                + "ORDER BY score DESC, id ASC "
                + "LIMIT ?";

        List<Object> allArgs = new java.util.ArrayList<>(scoreArgs);
        allArgs.add(viewerId);
        allArgs.add(viewerId);
        allArgs.add(viewerId);
        if (hasType) allArgs.add(docTypeFilter);
        excludeTerms.forEach(term -> allArgs.add("%" + likeEscape(term) + "%"));
        allArgs.addAll(matchArgs);
        allArgs.add(limit);

        return jdbc.query(sql, (rs, i) -> new Candidate(
                rs.getLong("id"),
                rs.getString("doc_type"),
                rs.getObject("target_id", UUID.class),
                rs.getString("title"),
                rs.getString("alt_titles"),
                rs.getString("body"),
                rs.getString("source_label"),
                rs.getDouble("score")
        ), allArgs.toArray());
    }

    private static List<String> splitQueryTerms(String query) {
        String[] raw = query.split("[\\s：:·・/|,，;；!?！？()（）【】《》\\-]+");
        List<String> terms = new java.util.ArrayList<>();
        for (String r : raw) {
            String t = r.trim();
            if (t.length() >= 2 && !terms.contains(t)) {
                terms.add(t);
            }
            if (terms.size() >= 6) break;
        }
        return terms;
    }

    /**
     * 方案 B：pgvector 余弦语义召回（授权前置 + 同模型过滤，严禁混用不同模型向量）。
     */
    public List<Candidate> searchVector(UUID viewerId, String vectorLiteral, String embeddingModel,
                                        String docTypeFilter, int limit, List<String> excludeTerms) {
        String typeClause = (docTypeFilter == null || docTypeFilter.isBlank()) ? "" : " AND doc_type = ? ";
        String sql = """
                SELECT id, doc_type, target_id, title, alt_titles, body, source_label,
                       1.0 - (embedding <=> ?::vector) AS score
                  FROM search_documents
                 WHERE
                """ + DOCUMENT_ACCESS + """
                   AND embedding IS NOT NULL
                   AND embedding_model = ?
                """ + typeClause + EXCLUDE_TERM.repeat(excludeTerms.size()) + """
                 ORDER BY embedding <=> ?::vector ASC, id ASC
                 LIMIT ?
                """;
        List<Object> args = new java.util.ArrayList<>();
        java.util.Collections.addAll(args, vectorLiteral, viewerId, viewerId, viewerId, embeddingModel);
        if (!typeClause.isEmpty()) args.add(docTypeFilter);
        excludeTerms.forEach(term -> args.add("%" + likeEscape(term) + "%"));
        args.add(vectorLiteral);
        args.add(limit);
        return jdbc.query(sql, (rs, i) -> new Candidate(
                rs.getLong("id"),
                rs.getString("doc_type"),
                rs.getObject("target_id", UUID.class),
                rs.getString("title"),
                rs.getString("alt_titles"),
                rs.getString("body"),
                rs.getString("source_label"),
                rs.getDouble("score")
        ), args.toArray());
    }

    /**
     * 按最终命中结果的 (docType, targetId) 批量富化前端展示与跳转元数据（最多 2 条主键 IN 查询）。
     * 底层目录表缺失对应行时静默忽略，不丢弃命中、不抛错。
     */
    public Map<String, HitMetadata> loadHitMetadata(List<Candidate> hits) {
        if (hits == null || hits.isEmpty()) return Map.of();
        List<UUID> animeIds = new java.util.ArrayList<>();
        List<UUID> mangaIds = new java.util.ArrayList<>();
        for (var h : hits) {
            if (TYPE_ANIME_CATALOG.equals(h.docType())) animeIds.add(h.targetId());
            else if (TYPE_MANGA_CATALOG.equals(h.docType())) mangaIds.add(h.targetId());
        }
        Map<String, HitMetadata> out = new LinkedHashMap<>();
        if (!animeIds.isEmpty()) {
            String placeholders = String.join(",", java.util.Collections.nCopies(animeIds.size(), "?"));
            String sql = """
                    SELECT e.id, e.cover_url, e.remarks, e.work_id, e.bangumi_subject_id, b.rating
                      FROM external_catalog_items e
                      LEFT JOIN bangumi_subjects b ON b.subject_id = e.bangumi_subject_id
                     WHERE e.id IN (""" + placeholders + ")";
            jdbc.query(sql, rs -> {
                UUID id = rs.getObject("id", UUID.class);
                Long subjectId = rs.getObject("bangumi_subject_id") == null
                        ? null : rs.getLong("bangumi_subject_id");
                String rawCover = rs.getString("cover_url");
                String cover = subjectId != null
                        ? "/api/v1/bangumi-covers/" + subjectId + "?size=large"
                        : (rawCover != null && !rawCover.isBlank() ? rawCover : null);
                String remarks = rs.getString("remarks");
                java.math.BigDecimal bd = rs.getBigDecimal("rating");
                Double rating = bd == null ? null : bd.doubleValue();
                UUID workId = rs.getObject("work_id", UUID.class);
                out.put(hitMetaKey(TYPE_ANIME_CATALOG, id), new HitMetadata(
                        cover,
                        remarks != null && !remarks.isBlank() ? remarks : null,
                        rating, workId, null, null));
            }, animeIds.toArray());
        }
        if (!mangaIds.isEmpty()) {
            String placeholders = String.join(",", java.util.Collections.nCopies(mangaIds.size(), "?"));
            String sql = """
                    SELECT id, source, source_item_id, cover_url, remarks
                      FROM manga_catalog_items
                     WHERE id IN (""" + placeholders + ")";
            jdbc.query(sql, rs -> {
                UUID id = rs.getObject("id", UUID.class);
                String source = rs.getString("source");
                String sourceItemId = rs.getString("source_item_id");
                String rawCover = rs.getString("cover_url");
                String remarks = rs.getString("remarks");
                out.put(hitMetaKey(TYPE_MANGA_CATALOG, id), new HitMetadata(
                        rawCover != null && !rawCover.isBlank() ? rawCover : null,
                        remarks != null && !remarks.isBlank() ? remarks : null,
                        null, null, source, sourceItemId));
            }, mangaIds.toArray());
        }
        return out;
    }

    public static String hitMetaKey(String docType, UUID targetId) {
        return docType + ":" + targetId;
    }

    /** 测量主表与各索引实际磁盘体积（用于 Benchmark 成本报告）。 */
    public Map<String, Long> relationSizesBytes() {
        Map<String, Long> sizes = new LinkedHashMap<>();
        List<String> rels = List.of(
                "search_documents",
                "idx_search_docs_text_trgm",
                "idx_search_docs_title_trgm",
                "idx_search_docs_embedding_hnsw",
                "idx_search_docs_visibility"
        );
        for (String rel : rels) {
            Long bytes = jdbc.queryForObject("SELECT pg_relation_size(?::regclass)", Long.class, rel);
            sizes.put(rel, bytes == null ? 0L : bytes);
        }
        return sizes;
    }

    public static String buildSearchText(String title, String altTitles, String body) {
        StringBuilder sb = new StringBuilder();
        if (title != null && !title.isBlank()) sb.append(title.trim());
        if (altTitles != null && !altTitles.isBlank()) {
            if (!sb.isEmpty()) sb.append('\n');
            sb.append(altTitles.trim());
        }
        if (body != null && !body.isBlank()) {
            if (!sb.isEmpty()) sb.append('\n');
            sb.append(body.trim());
        }
        return sb.toString();
    }

    private static String likeEscape(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
