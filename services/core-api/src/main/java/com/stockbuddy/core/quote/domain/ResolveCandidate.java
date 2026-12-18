package com.stockbuddy.core.quote.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One resolved stock candidate. A company listed in both markets yields two
 * independent entries — {@code A_SHARE:1.601318} and {@code HK_STOCK:116.02318}
 * are never merged, and each carries its own currency.
 *
 * <p>{@code inWatchlist} is scoped to the caller and is never shared across users.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ResolveCandidate(String market,
                               String secid,
                               String name,
                               String currency,
                               String board,
                               boolean inWatchlist) {
}
