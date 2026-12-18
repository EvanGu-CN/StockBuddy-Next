package com.stockbuddy.core.controller.dto;

import java.time.LocalDateTime;

/**
 * One fan-out sub task. The trailing fields are read-only observability for the task center
 * (M-06): model, repair attempts, LLM tokens, latency, charged points and the idempotent
 * refund flag. Nothing here can change a price level.
 *
 * <p>{@code evidenceReportJson} is the O-02 evidence attribution: which providers were searched,
 * what each returned, which failed or were skipped and how long they took. It exists because a
 * refused valuation ({@code EVIDENCE_INSUFFICIENT}) never produces an {@code ai_valuations} row.
 */
public record TaskItemView(Long id, String subTaskId, Long watchlistStockId, String stockName,
                           String market, String secid, String status, String singleflightRole,
                           boolean cacheHit, String errorCode, String errorMessage,
                           String valuationMode, boolean degraded, String modelUsed,
                           Integer repairAttempts, Integer promptTokens, Integer completionTokens,
                           Integer latencyMs, int unitPoints, boolean refunded, Long resultId,
                           LocalDateTime finishedAt, String evidenceReportJson) {
}
