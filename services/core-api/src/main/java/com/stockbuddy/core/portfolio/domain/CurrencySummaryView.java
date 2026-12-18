package com.stockbuddy.core.portfolio.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;

/**
 * Per-currency portfolio summary. Currencies are never converted or merged; the frontend
 * shows CNY and HKD side by side. {@code marketValue=null} means at least one quote was
 * missing, and then unrealized PnL / total assets / XIRR are {@code null} too instead of
 * silently under-counting.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record CurrencySummaryView(
        String currency,
        BigDecimal cash,
        BigDecimal marketValue,
        BigDecimal costValue,
        BigDecimal unrealizedPnl,
        BigDecimal realizedPnl,
        BigDecimal totalAssets,
        String xirr,
        boolean quoteMissing) {
}
