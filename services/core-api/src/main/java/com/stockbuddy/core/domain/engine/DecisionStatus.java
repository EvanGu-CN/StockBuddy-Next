package com.stockbuddy.core.domain.engine;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;

/**
 * Deterministic decision status of one watchlist row (design doc §7.2).
 *
 * <p>{@code zone} is one of {@code INVALID / UNCONFIGURED / BUY_TRIGGERED / SELL_TRIGGERED /
 * WAITING}; {@code tier} is the 1-based deepest triggered buy/sell level (null otherwise).
 *
 * <p>{@code distancePct} follows {@code (nextPrice / price - 1) × 100}: positive means the
 * next boundary is above the current price ("再涨"), negative means below ("再跌").
 * Percentages are 0-based magnitudes (e.g. {@code 12.34} means 12.34%), matching the
 * project-wide serialisation rule; amounts stay {@link BigDecimal}.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record DecisionStatus(
        String zone,
        Integer tier,
        String label,
        String reason,
        BigDecimal nextPrice,
        BigDecimal distancePct,
        Integer rank,
        TradingSpace tradingSpace,
        BigDecimal aiGapPct) {

    public static final String INVALID = "INVALID";
    public static final String UNCONFIGURED = "UNCONFIGURED";
    public static final String BUY_TRIGGERED = "BUY_TRIGGERED";
    public static final String SELL_TRIGGERED = "SELL_TRIGGERED";
    public static final String WAITING = "WAITING";

    static DecisionStatus invalid(String label, String reason) {
        return new DecisionStatus(INVALID, null, label, reason, null, null, null, null, null);
    }

    static DecisionStatus unconfigured() {
        return new DecisionStatus(UNCONFIGURED, null, "待设价格计划", null, null, null, null, null, null);
    }
}
