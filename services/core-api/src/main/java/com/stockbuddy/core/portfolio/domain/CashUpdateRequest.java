package com.stockbuddy.core.portfolio.domain;

import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;

public record CashUpdateRequest(
        @NotNull String currency,
        @NotNull BigDecimal availableCash) {
}
