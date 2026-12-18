package com.stockbuddy.core.settings.domain;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;

/**
 * Trading-space threshold override. The three values must satisfy
 * {@code 0 <= t1 < t2 < t3 <= 1000} with one decimal — the strict ordering is checked in
 * the service because bean validation cannot express cross-field comparisons.
 */
public record TradingSpaceSettingsRequest(
        @NotNull @DecimalMin("0.0") @DecimalMax("1000.0") BigDecimal threshold1,
        @NotNull @DecimalMin("0.0") @DecimalMax("1000.0") BigDecimal threshold2,
        @NotNull @DecimalMin("0.0") @DecimalMax("1000.0") BigDecimal threshold3) {
}
