package com.stockbuddy.core.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * Newest AI valuation summary attached to a watchlist row when {@code include=ai} (F-06).
 *
 * <p>The full report is intentionally not embedded: the list only needs the weighted value
 * for the AI gap and a pointer to the detail endpoint.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record LatestValuationView(
        Long id,
        BigDecimal weightedValue,
        String currency,
        LocalDate dataAsOf,
        String uncertainty,
        String structureStatus,
        LocalDateTime createdAt) {
}
