package com.stockbuddy.core.quote.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Latest AI valuation of the current user for this entity, expressed as a band:
 * {@code low} = bear, {@code mid} = base, {@code high} = bull, plus the validated
 * weighted present value. All members stay {@code null} when the report is
 * degraded or has no structured scenarios.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ValuationOverlay(Long valuationId,
                               String weightedValue,
                               String low,
                               String mid,
                               String high,
                               String dataAsOf,
                               String currency) {
}
