package com.stockbuddy.core.market.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;

/**
 * One index snapshot row. Numbers are {@link BigDecimal}; a value the source did not
 * publish stays {@code null} — never {@code 0}.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record IndexQuoteView(String code,
                             String emSecid,
                             String region,
                             String name,
                             String currency,
                             BigDecimal last,
                             BigDecimal change,
                             BigDecimal changePct,
                             BigDecimal open,
                             BigDecimal high,
                             BigDecimal low,
                             BigDecimal prevClose,
                             BigDecimal turnover,
                             String asOf,
                             String error) {
}
