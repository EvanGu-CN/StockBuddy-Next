package com.stockbuddy.core.settings.domain;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.math.BigDecimal;

/**
 * Automatic ladder pre-fill switch. {@code AUTO} derives the ladder geometrically from the
 * valuation; {@code FIXED} uses {@code stepPct}. Disabling it only stops the pre-fill, the
 * user's stored prices are untouched.
 */
public record PriceLadderAutoRequest(
        @NotNull Boolean enabled,
        @NotNull @Pattern(regexp = "AUTO|FIXED") String mode,
        @NotNull @DecimalMin("0.5") @DecimalMax("20.0") BigDecimal stepPct) {
}
