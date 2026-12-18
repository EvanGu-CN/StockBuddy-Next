package com.stockbuddy.core.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;

/**
 * Decision column of the enhanced watchlist (F-06), computed by {@code DecisionStatusEngine}.
 *
 * <p>{@code nextType/nextTier/nextPrice} describe the next actionable boundary;
 * {@code distancePct} is {@code (nextPrice / price - 1) × 100} (positive = the boundary is
 * above the current price). {@code buyDistancePct} / {@code sellDistancePct} always measure
 * the distance to buy1 / sell1 so the list can show both sides without extra calls.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record StockDecisionView(
        String zone,
        Integer tier,
        String label,
        String reason,
        String nextType,
        Integer nextTier,
        BigDecimal nextPrice,
        BigDecimal distancePct,
        BigDecimal buyDistancePct,
        BigDecimal sellDistancePct) {
}
