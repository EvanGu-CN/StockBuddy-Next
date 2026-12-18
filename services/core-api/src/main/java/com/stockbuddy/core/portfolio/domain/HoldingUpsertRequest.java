package com.stockbuddy.core.portfolio.domain;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/**
 * Create / update payload of one position. {@code currency} is always derived from
 * {@code market} (CNY for A shares, HKD for HK stocks); a mismatching currency in the
 * payload is rejected rather than silently rewritten.
 */
public record HoldingUpsertRequest(
        Long stockId,
        @NotBlank @Size(max = 80) String stockName,
        @NotBlank String market,
        @NotBlank @Size(max = 20) String secid,
        String currency,
        @NotNull @DecimalMin(value = "0.0", inclusive = true) BigDecimal quantity,
        @NotNull @DecimalMin(value = "0.0", inclusive = true) BigDecimal averageCost,
        @DecimalMin(value = "0.0", inclusive = true) @DecimalMax(value = "100.0", inclusive = true)
        BigDecimal targetWeightPct) {
}
