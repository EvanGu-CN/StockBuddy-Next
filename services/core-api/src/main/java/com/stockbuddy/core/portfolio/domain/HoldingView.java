package com.stockbuddy.core.portfolio.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Holding row. {@code costValue = quantity × averageCost} is computed with
 * {@link BigDecimal} on the server; the frontend never multiplies money.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record HoldingView(
        Long id,
        Long stockId,
        String stockName,
        String market,
        String secid,
        String currency,
        BigDecimal quantity,
        BigDecimal averageCost,
        BigDecimal costValue,
        BigDecimal targetWeightPct,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
}
