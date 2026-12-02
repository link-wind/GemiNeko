package com.mangashelf.retrieval;

import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 确定性毫秒级轻量 Reranker（方案 D：benchmark-and-optimize-hybrid-search / upgrade-multilingual-embedding-and-rerank）：
 * 零外网依赖、零 GPU 依赖，在 Hybrid Top-K 候选上融合 5 项可解释信号：
 * RRF 共识分、标题/别名精确与前缀命中、候选池 IDF 加权中英文词元/2-gram 覆盖率、字面分与语义余弦分。
 */
@Component
public class LightweightReranker {

    public record CandidateFeatures(
            SearchDocumentRepository.Candidate doc,
            double rrfScore,
            double lexicalScore,
            double vectorScore) {
    }

    public record RankedCandidate(
            SearchDocumentRepository.Candidate doc,
            double finalScore,
            double rrfScore,
            double lexicalScore,
            double vectorScore) {
    }

    public record Weights(
            double rrfWeight,
            double exactTitleWeight,
            double tokenCoverageWeight,
            double lexicalWeight,
            double vectorWeight) {

        /** 经多语言向量升级与 dev 集校准后的均衡权重。 */
        public static final Weights DEFAULT = new Weights(0.30, 0.25, 0.18, 0.07, 0.20);
    }

    public List<RankedCandidate> rerank(String query, List<CandidateFeatures> candidates, Weights weights, int limit) {
        if (candidates.isEmpty()) return List.of();
        String normQ = normalize(query);
        Set<String> queryTokens = extractTokens(normQ);

        List<String> normalizedDocs = candidates.stream()
                .map(c -> normalize(c.doc().title() + " " + c.doc().altTitles() + " " + c.doc().body()))
                .toList();
        Map<String, Double> poolIdf = computePoolIdf(queryTokens, normalizedDocs);

        double maxRrf = candidates.stream().mapToDouble(CandidateFeatures::rrfScore).max().orElse(1.0);
        double maxLex = candidates.stream().mapToDouble(CandidateFeatures::lexicalScore).max().orElse(1.0);
        double minPosVec = candidates.stream()
                .mapToDouble(CandidateFeatures::vectorScore)
                .filter(s -> s > 0)
                .min().orElse(0.0);
        double maxVec = candidates.stream()
                .mapToDouble(CandidateFeatures::vectorScore)
                .filter(s -> s > 0)
                .max().orElse(0.0);

        List<RankedCandidate> scored = new java.util.ArrayList<>(candidates.size());
        for (int i = 0; i < candidates.size(); i++) {
            CandidateFeatures c = candidates.get(i);
            double rrfNorm = maxRrf > 0 ? c.rrfScore() / maxRrf : 0.0;
            double lexNorm = maxLex > 0 ? c.lexicalScore() / maxLex : 0.0;
            double vecNorm;
            if (c.vectorScore() <= 0) {
                vecNorm = 0.0;
            } else if (maxVec > minPosVec) {
                vecNorm = 0.15 + 0.85 * ((c.vectorScore() - minPosVec) / (maxVec - minPosVec));
            } else {
                vecNorm = 1.0;
            }

            double titleBoost = computeTitleMatch(normQ, c.doc().title(), c.doc().altTitles());
            double coverage = computeIdfCoverage(queryTokens, normalizedDocs.get(i), poolIdf);

            double score = weights.rrfWeight() * rrfNorm
                    + weights.exactTitleWeight() * titleBoost
                    + weights.tokenCoverageWeight() * coverage
                    + weights.lexicalWeight() * lexNorm
                    + weights.vectorWeight() * vecNorm;
            scored.add(new RankedCandidate(c.doc(), score, c.rrfScore(), c.lexicalScore(), c.vectorScore()));
        }

        return scored.stream()
                .sorted(Comparator.comparingDouble(RankedCandidate::finalScore).reversed()
                        .thenComparingLong(r -> r.doc().id()))
                .limit(limit)
                .toList();
    }

    static double computeTitleMatch(String normQ, String title, String altTitles) {
        if (normQ.isEmpty()) return 0.0;
        String normTitle = normalize(title);
        String normAlt = normalize(altTitles);
        if (normTitle.equals(normQ) || containsExactSegment(normAlt, normQ)) {
            return 1.0;
        }
        if (normTitle.startsWith(normQ) || normAlt.startsWith(normQ)) {
            return 0.85;
        }
        if (normTitle.contains(normQ) || normAlt.contains(normQ)) {
            return 0.65;
        }
        // 反向包含：查询比标题略长（如带季数/后缀/口语词）
        if (!normTitle.isEmpty() && normTitle.length() >= 2 && normQ.contains(normTitle)) {
            return 0.55;
        }
        return 0.0;
    }

    /** 计算候选池内各 query token 的平滑逆文档频率（稀缺区分词权重高于高频通用词）。 */
    static Map<String, Double> computePoolIdf(Set<String> queryTokens, List<String> normalizedDocs) {
        Map<String, Double> idf = new HashMap<>(queryTokens.size());
        int n = normalizedDocs.size();
        for (String tok : queryTokens) {
            int df = 0;
            for (String doc : normalizedDocs) {
                if (doc.contains(tok)) {
                    df++;
                }
            }
            idf.put(tok, Math.log(1.0 + (n + 1.0) / (df + 1.0)));
        }
        return idf;
    }

    static double computeIdfCoverage(Set<String> queryTokens, String normDoc, Map<String, Double> poolIdf) {
        if (queryTokens.isEmpty() || normDoc.isEmpty()) return 0.0;
        double totalWeight = 0.0;
        double hitWeight = 0.0;
        for (String tok : queryTokens) {
            double w = poolIdf.getOrDefault(tok, 1.0);
            totalWeight += w;
            if (normDoc.contains(tok)) {
                hitWeight += w;
            }
        }
        return totalWeight > 0 ? hitWeight / totalWeight : 0.0;
    }

    static double computeCoverage(Set<String> queryTokens, String docText) {
        if (queryTokens.isEmpty()) return 0.0;
        String normDoc = normalize(docText);
        if (normDoc.isEmpty()) return 0.0;
        int hit = 0;
        for (String tok : queryTokens) {
            if (normDoc.contains(tok)) {
                hit++;
            }
        }
        return (double) hit / queryTokens.size();
    }

    /** 提取英文单词与 CJK 字符/2-gram，适配中日英混合动漫标题与简介。 */
    static Set<String> extractTokens(String norm) {
        Set<String> tokens = new HashSet<>();
        if (norm.isEmpty()) return tokens;
        StringBuilder latin = new StringBuilder();
        StringBuilder cjk = new StringBuilder();
        for (int i = 0; i < norm.length(); i++) {
            char ch = norm.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')) {
                flushCjk(cjk, tokens);
                latin.append(ch);
            } else if (isCjk(ch)) {
                flushLatin(latin, tokens);
                cjk.append(ch);
            } else {
                flushLatin(latin, tokens);
                flushCjk(cjk, tokens);
            }
        }
        flushLatin(latin, tokens);
        flushCjk(cjk, tokens);
        return tokens;
    }

    private static void flushLatin(StringBuilder latin, Set<String> out) {
        if (latin.length() >= 2) {
            out.add(latin.toString());
        }
        latin.setLength(0);
    }

    private static void flushCjk(StringBuilder cjk, Set<String> out) {
        int len = cjk.length();
        if (len == 1) {
            out.add(cjk.toString());
        } else if (len >= 2) {
            for (int i = 0; i < len - 1; i++) {
                out.add(cjk.substring(i, i + 2));
            }
        }
        cjk.setLength(0);
    }

    private static boolean containsExactSegment(String normAlt, String normQ) {
        if (normAlt.isEmpty()) return false;
        for (String seg : normAlt.split("[/|｜,，;；]+")) {
            if (seg.trim().equals(normQ)) return true;
        }
        return false;
    }

    private static boolean isCjk(char ch) {
        Character.UnicodeBlock block = Character.UnicodeBlock.of(ch);
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || block == Character.UnicodeBlock.HIRAGANA
                || block == Character.UnicodeBlock.KATAKANA;
    }

    static String normalize(String raw) {
        if (raw == null) return "";
        return raw.toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{Punct}\\s：:·・!！?？「」『』（）()【】《》—\\-]+", " ")
                .trim();
    }
}
