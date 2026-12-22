package com.stockbuddy.core.portfolio.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Portfolio summary envelope. {@code fxNote} documents the conversion stance: the backend
 * deliberately does not convert CNY/HKD, so no hidden FX assumption can leak into the total.
 * {@code referenceFxRate} is strictly informational for manual awareness.
 * {@code quotes} exposes the exact {@code market:secid -> price} snapshot used to compute
 * {@code currencies} so the UI table and summary card never drift apart.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record PortfolioSummaryView(
        String fxNote,
        LocalDateTime asOf,
        String quotesAsOf,
        List<CurrencySummaryView> currencies,
        BigDecimal referenceFxRate,
        String referenceFxPair,
        String referenceFxAsOf,
        Boolean referenceFxStale,
        Map<String, BigDecimal> quotes) {

    public PortfolioSummaryView {
        currencies = currencies == null ? List.of() : List.copyOf(currencies);
        if (quotes == null || quotes.isEmpty()) {
            quotes = Map.of();
        } else {
            Map<String, BigDecimal> copy = new LinkedHashMap<>();
            quotes.forEach((k, v) -> {
                if (k != null && v != null) {
                    copy.put(k, v);
                }
            });
            quotes = Collections.unmodifiableMap(copy);
        }
    }

    public PortfolioSummaryView(String fxNote, LocalDateTime asOf, List<CurrencySummaryView> currencies) {
        this(fxNote, asOf, null, currencies, null, null, null, null, Map.of());
    }

    public PortfolioSummaryView(String fxNote, LocalDateTime asOf, List<CurrencySummaryView> currencies,
                                BigDecimal referenceFxRate, String referenceFxPair,
                                String referenceFxAsOf, Boolean referenceFxStale) {
        this(fxNote, asOf, null, currencies, referenceFxRate, referenceFxPair, referenceFxAsOf,
                referenceFxStale, Map.of());
    }
}
