package com.stockbuddy.core.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.stockbuddy.core.quote.domain.QuoteSnapshot;

/**
 * Compact quote column of the enhanced watchlist (F-06).
 *
 * <p>Only the fields the list actually renders are exposed; a missing upstream value stays
 * {@code null} and {@code stale=true} marks a last-known-good snapshot. The full snapshot is
 * still available from {@code GET /api/v2/quotes}.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record StockQuoteView(
        String last,
        String changePct,
        String asOf,
        boolean stale,
        String source) {

    public static StockQuoteView of(QuoteSnapshot snapshot) {
        if (snapshot == null) {
            return null;
        }
        return new StockQuoteView(snapshot.last(), snapshot.changePct(), snapshot.asOf(),
                snapshot.stale(), snapshot.source());
    }
}
