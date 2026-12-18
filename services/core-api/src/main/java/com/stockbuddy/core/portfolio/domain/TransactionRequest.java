package com.stockbuddy.core.portfolio.domain;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * One ledger row. {@code holdingId} is optional: when absent the service resolves (or
 * creates) the holding by {@code (market, secid)}. Quantity is signed only for
 * {@code ADJUSTMENT}; every other type validates its own sign in the service.
 */
public record TransactionRequest(
        Long holdingId,
        @NotBlank @Size(max = 80) String stockName,
        @NotBlank String market,
        @NotBlank @Size(max = 20) String secid,
        @NotBlank String txType,
        @NotNull LocalDate tradeDate,
        BigDecimal quantity,
        BigDecimal price,
        BigDecimal fee,
        BigDecimal cashAmount,
        @Size(max = 255) String note) {
}
