package com.stockbuddy.core.market.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;

/**
 * Advance / decline breadth for one trading day.
 *
 * <p>Every count is nullable: a count that could not be proven stays {@code null} instead of
 * being estimated. {@code upDownRatio} is derived in Java with {@link BigDecimal}.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record MarketBreadthView(String tradeDate,
                                Integer total,
                                Integer up,
                                Integer down,
                                Integer flat,
                                Integer unknown,
                                Integer limitUp,
                                Integer limitDown,
                                BigDecimal upDownRatio,
                                String method,
                                String note) {
}
