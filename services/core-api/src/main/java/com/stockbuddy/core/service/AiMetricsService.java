package com.stockbuddy.core.service;

import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Set;

/**
 * Business-level metrics for Grafana (O-04).
 *
 * <p>All labels are bounded: pipeline ∈ {valuation, research, job}, status is a small enum,
 * provider and source keys come from the evidence report (rag/fundamentals/announcement/
 * tavily), never user input. This keeps Prometheus cardinality predictable.
 */
@Service
public class AiMetricsService {

    private static final Set<String> RAG_CHANNELS = Set.of("dense", "sparse", "fused", "reranked");
    private static final Set<String> RAG_FRESHNESS = Set.of("FRESH", "RECENT", "STALE", "UNKNOWN");

    private final MeterRegistry registry;

    public AiMetricsService(MeterRegistry registry) {
        this.registry = registry;
    }

    public void outcome(String pipeline, String status) {
        Counter.builder("stockbuddy_ai_outcome_total")
                .tag("pipeline", pipeline)
                .tag("status", normalizeStatus(status))
                .register(registry)
                .increment();
    }

    public void llmTokens(String pipeline, long promptTokens, long completionTokens) {
        if (promptTokens > 0) {
            Counter.builder("stockbuddy_ai_llm_tokens_total")
                    .tag("pipeline", pipeline)
                    .tag("type", "prompt")
                    .register(registry)
                    .increment(promptTokens);
        }
        if (completionTokens > 0) {
            Counter.builder("stockbuddy_ai_llm_tokens_total")
                    .tag("pipeline", pipeline)
                    .tag("type", "completion")
                    .register(registry)
                    .increment(completionTokens);
        }
    }

    /** 任务总耗时（取证 + 两阶段 LLM）；Grafana 用 p50/p95 看长尾。 */
    public void taskLatency(String pipeline, String status, long latencyMs) {
        if (latencyMs <= 0) {
            return;
        }
        Timer.builder("stockbuddy_ai_task_latency")
                .description("AI task wall-clock latency including evidence and LLM stages")
                .tag("pipeline", pipeline)
                .tag("status", normalizeStatus(status))
                .publishPercentiles(0.5, 0.95)
                .register(registry)
                .record(Duration.ofMillis(latencyMs));
    }

    /**
     * Evidence attribution from the result event (`evidenceReport`):
     * total items distribution, per-source counts and per-provider health.
     */
    public void evidence(String pipeline, JsonNode report) {
        if (report == null || !report.isObject()) {
            return;
        }
        DistributionSummary.builder("stockbuddy_ai_evidence_items")
                .description("Evidence items selected into the prompt per task")
                .tag("pipeline", pipeline)
                .publishPercentileHistogram()
                .register(registry)
                .record(Math.max(0, report.path("total").asInt(0)));

        JsonNode returned = report.path("returnedCounts");
        if (returned.isObject()) {
            returned.fields().forEachRemaining(entry -> Counter.builder("stockbuddy_ai_evidence_source_total")
                    .tag("pipeline", pipeline)
                    .tag("source", entry.getKey())
                    .register(registry)
                    .increment(Math.max(0, entry.getValue().asInt(0))));
        }

        JsonNode providers = report.path("providers");
        if (providers.isObject()) {
            providers.fields().forEachRemaining(entry -> Counter.builder("stockbuddy_ai_provider_total")
                    .tag("pipeline", pipeline)
                    .tag("provider", entry.getKey())
                    .tag("status", providerStatus(entry.getValue()))
                    .register(registry)
                    .increment());
        }
    }

    /** 退款率 = refund_total / outcome_total（Grafana 侧做除法）。 */
    public void refund(String pipeline, int points) {        if (points <= 0) {
            return;
        }
        Counter.builder("stockbuddy_ai_refund_total")
                .tag("pipeline", pipeline)
                .register(registry)
                .increment();
        Counter.builder("stockbuddy_ai_refund_points_total")
                .tag("pipeline", pipeline)
                .register(registry)
                .increment(points);
    }

    /**
     * O-05：RAG 检索每步一个指标——召回通道条数、重排得分、时效性分布、跨报告期冲突。
     *
     * <p>标签只接受固定枚举，Python 侧新增通道时不会把任意字符串灌进 Prometheus。
     */
    public void ragSearch() {
        Counter.builder("stockbuddy_rag_search_total")
                .description("RAG search requests that returned a retrieval summary")
                .register(registry)
                .increment();
    }

    public void ragChannel(String channel, int count) {
        if (count <= 0 || !RAG_CHANNELS.contains(channel)) {
            return;
        }
        Counter.builder("stockbuddy_rag_recall_total")
                .description("Retrieved chunks per recall/fusion stage")
                .tag("channel", channel)
                .register(registry)
                .increment(count);
    }

    public void ragFreshness(String state, int count) {
        if (count <= 0 || !RAG_FRESHNESS.contains(state)) {
            return;
        }
        Counter.builder("stockbuddy_rag_freshness_total")
                .description("Returned chunks by evidence freshness state")
                .tag("state", state)
                .register(registry)
                .increment(count);
    }

    public void ragRerank(String kind, double score) {
        if (!"top".equals(kind) && !"avg".equals(kind)) {
            return;
        }
        DistributionSummary.builder("stockbuddy_rag_rerank_score")
                .description("Rule-based rerank score after RRF fusion (0..1)")
                .tag("kind", kind)
                // 直接暴露 p50/p95 分位值，避免 0..1 分数在默认桶里挤成一档
                .publishPercentiles(0.5, 0.95)
                .register(registry)
                .record(Math.max(0.0, Math.min(1.0, score)));
    }

    public void ragConflicts(int conflicts) {
        if (conflicts <= 0) {
            return;
        }
        Counter.builder("stockbuddy_rag_conflict_total")
                .description("Same-metric conflicts across report periods in one search")
                .register(registry)
                .increment(conflicts);
    }

    private String normalizeStatus(String status) {
        return switch (status) {
            case "SUCCEEDED", "DONE" -> "success";
            case "PARTIAL_DEGRADED", "PARTIAL" -> "degraded";
            case "CANCELLED" -> "cancelled";
            default -> "failed";
        };
    }

    private String providerStatus(JsonNode detail) {
        if (!detail.isObject()) {
            return "UNKNOWN";
        }
        if (detail.hasNonNull("error")) {
            return "ERROR";
        }
        if (detail.hasNonNull("skipped")) {
            return "SKIPPED";
        }
        if (detail.path("degraded").asBoolean(false)) {
            return "DEGRADED";
        }
        return "OK";
    }
}
