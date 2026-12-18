package com.stockbuddy.core.service;

import com.stockbuddy.core.company.domain.FinanceReview;
import com.stockbuddy.core.controller.dto.LatestValuationView;
import com.stockbuddy.core.controller.dto.StockDecisionView;
import com.stockbuddy.core.controller.dto.StockQuoteView;
import com.stockbuddy.core.controller.dto.TradingSpaceView;

import java.math.BigDecimal;

/**
 * Optional columns computed for one watchlist row when {@code include} asks for them.
 * Every member stays {@code null} when the caller did not request it.
 */
public record WatchlistEnrichment(
        StockQuoteView quote,
        StockDecisionView decision,
        TradingSpaceView tradingSpace,
        FinanceReview financeReview,
        BigDecimal aiGapPct,
        LatestValuationView latestValuation) {

    public static final WatchlistEnrichment EMPTY =
            new WatchlistEnrichment(null, null, null, null, null, null);
}
