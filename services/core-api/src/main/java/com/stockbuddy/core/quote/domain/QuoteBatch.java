package com.stockbuddy.core.quote.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Batch quote response.
 *
 * <p>{@code sourceHealth}: {@code OK} (all entities from the primary source),
 * {@code DEGRADED} (backup source, stale last-known-good or partially missing) and
 * {@code DOWN} (no entity could be priced). The API still returns {@code 200} in the
 * {@code DOWN} case — degrading is a normal state, not a server error.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record QuoteBatch(List<QuoteSnapshot> items, String sourceHealth, String asOf) {

    public static final String HEALTH_OK = "OK";
    public static final String HEALTH_DEGRADED = "DEGRADED";
    public static final String HEALTH_DOWN = "DOWN";
}
