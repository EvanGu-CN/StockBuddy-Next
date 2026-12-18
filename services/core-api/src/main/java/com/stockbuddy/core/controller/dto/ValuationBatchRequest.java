package com.stockbuddy.core.controller.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Locale;

/**
 * Valuation batch request.
 *
 * <p>{@code valuationMode} was added by F-06 and is optional: a missing value means
 * {@code COMPREHENSIVE}, so every pre-F-06 caller keeps its exact behaviour. The mode is
 * forwarded to the Python runner through the outbox payload; it never changes the public
 * response contract.
 *
 * <p>{@code evidenceMode} (O-01) is also optional and defaults to {@code PIPELINE}: the
 * pre-fetch evidence pipeline. {@code AGENT} asks the Python runner to use a bounded tool
 * loop (max rounds / tool calls / token budget / fetch whitelist) and persist its trace
 * inside the evidence report.
 */
public record ValuationBatchRequest(
        @NotEmpty @Size(max = 50) List<@Valid StockTarget> stocks,
        String aiSource,
        String valuationMode,
        String evidenceMode) {

    public static final String QUICK = "QUICK";
    public static final String COMPREHENSIVE = "COMPREHENSIVE";
    public static final String EVIDENCE_PIPELINE = "PIPELINE";
    public static final String EVIDENCE_AGENT = "AGENT";

    /** Backward-compatible constructor used by existing callers and tests. */
    public ValuationBatchRequest(List<StockTarget> stocks, String aiSource) {
        this(stocks, aiSource, null, null);
    }

    public ValuationBatchRequest(List<StockTarget> stocks, String aiSource, String valuationMode) {
        this(stocks, aiSource, valuationMode, null);
    }

    public String normalizedValuationMode() {
        if (valuationMode == null || valuationMode.isBlank()) {
            return COMPREHENSIVE;
        }
        return valuationMode.trim().toUpperCase(Locale.ROOT);
    }

    public String normalizedEvidenceMode() {
        if (evidenceMode == null || evidenceMode.isBlank()) {
            return EVIDENCE_PIPELINE;
        }
        return evidenceMode.trim().toUpperCase(Locale.ROOT);
    }
}
