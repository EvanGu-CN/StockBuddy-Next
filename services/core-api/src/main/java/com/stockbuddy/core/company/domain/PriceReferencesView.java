package com.stockbuddy.core.company.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Read-only price reference for one watchlist row: three independent blocks plus notes
 * that spell out the calculation basis.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record PriceReferencesView(Long stockId,
                                  String market,
                                  String secid,
                                  String name,
                                  String currency,
                                  String quoteAsOf,
                                  String reportDate,
                                  ValuationBlock valuation,
                                  MultipleBlock pe,
                                  MultipleBlock pb,
                                  List<String> notes) {

    public PriceReferencesView {
        notes = notes == null ? List.of() : List.copyOf(notes);
    }
}
