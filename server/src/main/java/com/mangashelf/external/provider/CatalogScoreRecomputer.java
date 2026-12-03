package com.mangashelf.external.provider;

/**
 * 同步任务结束后的评分重算回调端口（Wave 4-B）：
 * 由 {@code external.discovery.CatalogRankingService} 实现，供 {@code external.anime} 与
 * {@code external.manga} 同步处理器单向调用，避免子包反向依赖 {@code discovery}。
 */
public interface CatalogScoreRecomputer {

    int recomputeAnimeScores();

    int recomputeMangaScores();
}
