package com.stockbuddy.core.company.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;

/**
 * Spot FX rate with its own cache metadata. {@code stale=true} means the upstream feed
 * was unavailable and the last known good rate is being served.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record FxRate(String base,
                     String quote,
                     BigDecimal rate,
                     String asOf,
                     boolean stale,
                     String source) {

    public FxRate asStale() {
        return stale ? this : new FxRate(base, quote, rate, asOf, true, source);
    }
}
