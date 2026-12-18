package com.stockbuddy.core.controller.dto;

import java.util.List;
import java.util.Map;

/**
 * O-05：检索摘要。每一步都可观测：召回通道条数（dense / sparse / fused / reranked）、
 * 重排得分、证据时效性分布，以及同一指标跨报告期的冲突。
 */
public record RagSearchResponse(List<RagSearchHit> items, int count, Retrieval retrieval) {

    public record Retrieval(
            Map<String, Integer> channels,
            Map<String, Integer> freshness,
            List<MetricConflict> conflicts,
            int poolSize,
            Double topRerankScore,
            Double avgRerankScore
    ) {
    }

    public record MetricConflict(String metric, String note, List<ConflictValue> values) {
    }

    public record ConflictValue(String value, String asOf, String chunkUid) {
    }
}
