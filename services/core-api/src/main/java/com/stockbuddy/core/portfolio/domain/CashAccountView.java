package com.stockbuddy.core.portfolio.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * One currency's cash account. A missing row is still returned as {@code 0.0000} with
 * {@code initialized=false}: "no cash recorded" is a real state, not missing market data.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record CashAccountView(
        String currency,
        BigDecimal availableCash,
        LocalDateTime updatedAt,
        boolean initialized) {
}
