package com.stockbuddy.core.quote.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Keyword lookup result. {@code sourceHealth=DOWN} means the provider could not be
 * reached: the answer is an explicit empty list, never a fabricated candidate.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ResolveResult(String query, String sourceHealth, List<ResolveCandidate> items) {

    public static final String HEALTH_OK = "OK";
    public static final String HEALTH_DOWN = "DOWN";

    public ResolveResult {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
