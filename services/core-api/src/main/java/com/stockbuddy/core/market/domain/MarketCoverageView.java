package com.stockbuddy.core.market.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Source coverage for the market page: which source answered which section, at what data
 * point, and which metrics have no free source at all. The unavailable list is part of the
 * contract — an absent metric is stated, never filled in.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record MarketCoverageView(List<SourceStatus> sources, List<String> unavailable) {

    public record SourceStatus(String section,
                               String source,
                               String status,
                               String asOf,
                               String tradeDate,
                               boolean stale,
                               String error) {
    }

    public MarketCoverageView {
        sources = sources == null ? List.of() : List.copyOf(sources);
        unavailable = unavailable == null ? List.of() : List.copyOf(unavailable);
    }
}
