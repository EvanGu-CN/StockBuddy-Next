package com.stockbuddy.core.company.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Fundamental snapshot payload for one watchlist row.
 *
 * <p>{@code status}: {@code OK} (periods available, possibly served from the local
 * snapshot), {@code MISSING} (upstream answered but has no usable period) or {@code DOWN}
 * (upstream unreachable and nothing cached). {@code stale} marks a successful cache read
 * whose refresh failed — the values are real, just older.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record FundamentalsView(Long stockId,
                               String market,
                               String secid,
                               String name,
                               String currency,
                               String source,
                               String fetchedAt,
                               String status,
                               boolean stale,
                               FundamentalPeriodView latest,
                               List<FundamentalSummaryLine> summary,
                               List<FundamentalPeriodView> periods,
                               FinanceReview financeReview) {

    public static final String STATUS_OK = "OK";
    public static final String STATUS_MISSING = "MISSING";
    public static final String STATUS_DOWN = "DOWN";

    public FundamentalsView {
        summary = summary == null ? List.of() : List.copyOf(summary);
        periods = periods == null ? List.of() : List.copyOf(periods);
    }
}
