package com.stockbuddy.core.quote.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Per-user overlay computed on every request and never cached: the caller's own
 * effective buy/sell tiers plus the latest AI valuation band for the same entity.
 *
 * <p>{@code reportDates} carries the locally stored reporting-period end dates
 * ({@code fundamental_snapshots.report_date}) so the chart can draw report markers
 * without calling any upstream. Dates are public facts, never user-specific.
 *
 * <p>{@code overlay == null} on the response means the user has neither this stock in
 * the watchlist nor a valuation for it, and no report period is stored.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record KlineOverlay(Long stockId,
                           String stockName,
                           int buyLevelsCount,
                           int sellLevelsCount,
                           List<LadderLevel> buyLevels,
                           List<LadderLevel> sellLevels,
                           ValuationOverlay valuation,
                           List<String> reportDates) {

    public KlineOverlay {
        buyLevels = buyLevels == null ? List.of() : List.copyOf(buyLevels);
        sellLevels = sellLevels == null ? List.of() : List.copyOf(sellLevels);
        reportDates = reportDates == null ? List.of() : List.copyOf(reportDates);
    }
}
