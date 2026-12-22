package com.stockbuddy.core.controller.dto;

import java.util.List;

/**
 * O-05：RAG 命中项。召回融合分（score）与重排分（rerankScore）同时暴露，
 * 前端可解释「为什么这条排在前面」，指标侧也能分别统计召回与重排。
 */
public record RagSearchHit(
        String chunkUid,
        String content,
        Double score,
        Double rerankScore,
        List<String> rerankReasons,
        List<String> channels,
        String sourceType,
        String fiscalPeriod,
        String asOf,
        String freshness,
        Integer ageDays,
        List<String> conflictMetrics,
        Integer pageNo,
        String sectionPath,
        Boolean isTable,
        String market,
        String secid,
        String docUid,
        String documentTitle,
        String fileName,
        String sourceUrl
) {
    public RagSearchHit(
            String chunkUid, String content, Double score, Double rerankScore,
            List<String> rerankReasons, List<String> channels, String sourceType,
            String fiscalPeriod, String asOf, String freshness, Integer ageDays,
            List<String> conflictMetrics, Integer pageNo, String sectionPath,
            Boolean isTable, String market, String secid) {
        this(chunkUid, content, score, rerankScore, rerankReasons, channels, sourceType,
                fiscalPeriod, asOf, freshness, ageDays, conflictMetrics, pageNo, sectionPath,
                isTable, market, secid, null, null, null, null);
    }
}
