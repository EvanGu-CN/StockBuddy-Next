package com.stockbuddy.core.market.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Six-section market observation payload. Each section carries its own status, so one failing
 * source never blanks the page and never hides the other five sections.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record MarketOverviewView(String generatedAt,
                                 boolean tradingSession,
                                 MarketSectionView<List<IndexQuoteView>> indices,
                                 MarketSectionView<List<IndexQuoteView>> external,
                                 MarketSectionView<List<IndexValuationView>> valuations,
                                 MarketSectionView<MarketBreadthView> breadth,
                                 MarketSectionView<MarketSectorView> sectors,
                                 MarketSectionView<MarketCoverageView> coverage) {
}
