package com.stockbuddy.core.market.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.List;

/**
 * Valuation percentile for one index, computed in Java from the persisted daily series.
 *
 * <p>The only valuation field the free source publishes is named {@code peg}; its semantics
 * are not officially documented, so the name is kept verbatim and no P/B is derived.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record IndexValuationView(String indexCode,
                                 String name,
                                 String window,
                                 String status,
                                 BigDecimal current,
                                 BigDecimal percentile,
                                 Integer sampleCount,
                                 String latestTradeDate,
                                 List<SeriesPoint> series,
                                 String note) {

    public record SeriesPoint(String tradeDate, BigDecimal close, BigDecimal peg) {
    }

    public IndexValuationView {
        series = series == null ? List.of() : List.copyOf(series);
    }
}
