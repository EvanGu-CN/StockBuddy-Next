package com.stockbuddy.core.portfolio.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Portfolio summary envelope. {@code fxNote} documents the conversion stance: the backend
 * deliberately does not convert CNY/HKD, so no hidden FX assumption can leak into the total.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record PortfolioSummaryView(
        String fxNote,
        LocalDateTime asOf,
        List<CurrencySummaryView> currencies) {

    public PortfolioSummaryView {
        currencies = currencies == null ? List.of() : List.copyOf(currencies);
    }
}
