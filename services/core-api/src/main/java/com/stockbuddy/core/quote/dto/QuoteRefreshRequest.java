package com.stockbuddy.core.quote.dto;

/**
 * Optional body of {@code POST /api/v2/quotes/refresh}.
 *
 * <p>{@code targets} uses the same {@code A_SHARE:1.601318,HK_STOCK:116.00700} syntax as
 * the GET endpoint; when omitted the caller's whole watchlist is refreshed.
 */
public record QuoteRefreshRequest(String targets) {
}
