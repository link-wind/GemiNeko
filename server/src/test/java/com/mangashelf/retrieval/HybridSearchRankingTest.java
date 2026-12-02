package com.mangashelf.retrieval;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 向量无答案门限与候选池 IDF 重排单元测试（upgrade-multilingual-embedding-and-rerank）。
 */
class HybridSearchRankingTest {

    private static SearchDocumentRepository.Candidate cand(long id, String title, String body, double score) {
        return new SearchDocumentRepository.Candidate(
                id, SearchDocumentRepository.TYPE_ANIME_CATALOG, UUID.randomUUID(),
                title, "", body, "番剧目录", score);
    }

    @Test
    void vectorGateRejectsFlatOutOfDomainDistribution() {
        List<SearchDocumentRepository.Candidate> flat = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            // 模拟中文无答案查询的平坦高基线分布（0.840 ~ 0.826，gap=0.011 < 0.022）
            flat.add(cand(i + 1, "噪声文档 " + i, "无关内容", 0.840 - i * 0.0007));
        }
        var kept = HybridDocumentSearchService.applyVectorGate(flat, HybridDocumentSearchService.VectorGate.DEFAULT);
        assertTrue(kept.isEmpty(), "平坦无答案分布应被门限拦截为空列表");
    }

    @Test
    void vectorGateKeepsPeakedRelevantHitsAndTrimsBackgroundTail() {
        List<SearchDocumentRepository.Candidate> peaked = new ArrayList<>();
        peaked.add(cand(1, "相关作品 A", "长生女法师踏上旅途", 0.905));
        peaked.add(cand(2, "相关作品 B", "冒险旅途", 0.870));
        for (int i = 0; i < 18; i++) {
            peaked.add(cand(i + 3, "背景条目 " + i, "园艺建筑科普", 0.835 - i * 0.0005));
        }
        var kept = HybridDocumentSearchService.applyVectorGate(peaked, HybridDocumentSearchService.VectorGate.DEFAULT);
        assertEquals(2, kept.size(), "显著高于背景基线的 2 条正例应被保留，背景尾巴应被滤除");
        assertEquals(1L, kept.get(0).id());
        assertEquals(2L, kept.get(1).id());
    }

    @Test
    void vectorGateRespectsSmallPoolWithoutDistributionRejection() {
        List<SearchDocumentRepository.Candidate> small = List.of(
                cand(1, "私人草稿 A", "秘密脚本", 0.78),
                cand(2, "私人草稿 B", "其他草稿", 0.77),
                cand(3, "极低分草稿 C", "不相关", 0.65)
        );
        var kept = HybridDocumentSearchService.applyVectorGate(small, HybridDocumentSearchService.VectorGate.DEFAULT);
        assertEquals(2, kept.size(), "小候选池不应触发分布门限，但仍应执行绝对余弦底线 0.72");
        assertEquals(1L, kept.get(0).id());
        assertEquals(2L, kept.get(1).id());
    }

    @Test
    void poolIdfBoostsRareDistinguishingTermsOverCommonTags() {
        LightweightReranker reranker = new LightweightReranker();
        // 构造候选池：绝大多数文档都含高频词“校园/青春”，仅目标文档含稀缺区分词“运动”
        List<LightweightReranker.CandidateFeatures> pool = new ArrayList<>();
        pool.add(new LightweightReranker.CandidateFeatures(
                cand(1, "高校音乐社", "校园 青春 乐队 吉它 演出", 1.0), 0.02, 0.8, 0.86));
        pool.add(new LightweightReranker.CandidateFeatures(
                cand(2, "高校天文社", "校园 青春 星空 观星 天台", 1.0), 0.02, 0.8, 0.86));
        pool.add(new LightweightReranker.CandidateFeatures(
                cand(3, "高校文学社", "校园 青春 读书 散文 日常", 1.0), 0.02, 0.8, 0.86));
        pool.add(new LightweightReranker.CandidateFeatures(
                cand(4, "高校绘画社", "校园 青春 美术 写生 画室", 1.0), 0.02, 0.8, 0.86));
        pool.add(new LightweightReranker.CandidateFeatures(
                cand(5, "热血排球部", "校园 运动 排球 比赛 竞技", 1.0), 0.02, 0.8, 0.86));

        var ranked = reranker.rerank("校园 青春 运动", pool, LightweightReranker.Weights.DEFAULT, 5);
        assertEquals(5L, ranked.getFirst().doc().id(),
                "候选池 IDF 应让命中稀缺词“运动”的文档排在仅命中高频词“校园+青春”的文档之前");
    }
}
