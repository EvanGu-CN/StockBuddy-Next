package com.stockbuddy.core.service;

import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Parsed query of the enhanced watchlist endpoint (F-06).
 *
 * <p>{@code include} is the only switch that turns on extra work: an empty set keeps the
 * endpoint byte-for-byte compatible with the pre-F-06 contract (no quote call, no decision
 * computation, no valuation lookup).
 */
public record WatchlistQuery(Set<String> include, Long groupId, Long tagId, String q, String sort) {

    public static final String INCLUDE_QUOTE = "quote";
    public static final String INCLUDE_DECISION = "decision";
    public static final String INCLUDE_AI = "ai";

    public static final String SORT_DECISION = "decision";
    public static final String SORT_NAME = "name";
    public static final String SORT_UPDATED = "updated";

    private static final Set<String> KNOWN_INCLUDE = Set.of(INCLUDE_QUOTE, INCLUDE_DECISION, INCLUDE_AI);
    private static final Set<String> KNOWN_SORT = Set.of(SORT_DECISION, SORT_NAME, SORT_UPDATED);

    public WatchlistQuery {
        include = include == null ? Set.of() : Set.copyOf(include);
        sort = sort == null || sort.isBlank() ? null : sort.trim().toLowerCase(Locale.ROOT);
    }

    public static WatchlistQuery none() {
        return new WatchlistQuery(Set.of(), null, null, null, null);
    }

    /**
     * Parses the comma separated {@code include} list and validates {@code sort}. Unknown
     * flags are rejected instead of silently ignored so a typo cannot masquerade as a
     * deliberate "no extra data" request.
     */
    public static WatchlistQuery of(String include, Long groupId, Long tagId, String q, String sort) {
        Set<String> flags = new LinkedHashSet<>();
        if (include != null && !include.isBlank()) {
            for (String raw : include.split(",")) {
                String flag = raw.trim().toLowerCase(Locale.ROOT);
                if (flag.isEmpty()) {
                    continue;
                }
                if (!KNOWN_INCLUDE.contains(flag)) {
                    throw new BusinessException(ErrorCode.VALIDATION_ERROR, "include 仅支持 quote, decision, ai");
                }
                flags.add(flag);
            }
        }
        String normalizedSort = sort == null || sort.isBlank() ? null : sort.trim().toLowerCase(Locale.ROOT);
        if (normalizedSort != null && !KNOWN_SORT.contains(normalizedSort)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "sort 仅支持 decision, name, updated");
        }
        // sorting by decision is meaningless without the decision column
        if (SORT_DECISION.equals(normalizedSort)) {
            flags.add(INCLUDE_DECISION);
        }
        String keyword = q == null || q.isBlank() ? null : q.trim();
        return new WatchlistQuery(flags, groupId, tagId, keyword, normalizedSort);
    }

    public boolean wants(String flag) {
        return include.contains(flag);
    }

    public boolean wantsAnyData() {
        return !include.isEmpty();
    }

    public boolean wantsDecision() {
        return wants(INCLUDE_DECISION);
    }

    public boolean wantsQuote() {
        return wants(INCLUDE_QUOTE) || wantsDecision() || wants(INCLUDE_AI);
    }

    public boolean wantsAi() {
        return wants(INCLUDE_AI);
    }
}
