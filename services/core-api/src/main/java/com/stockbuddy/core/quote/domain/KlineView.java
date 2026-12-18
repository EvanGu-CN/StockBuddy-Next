package com.stockbuddy.core.quote.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Chart payload: the public series plus the caller's private overlay.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record KlineView(String market,
                        String secid,
                        String range,
                        String currency,
                        String source,
                        String asOf,
                        String status,
                        List<KlinePoint> points,
                        KlineOverlay overlay) {

    public static KlineView of(KlineSeries series, KlineOverlay overlay) {
        return new KlineView(series.market(), series.secid(), series.range(), series.currency(),
                series.source(), series.asOf(), series.status(), series.points(), overlay);
    }
}
