package com.stockbuddy.core.market.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One market section with an explicit status, so a failing source is never rendered as
 * "no data" and never silently filled with zeros.
 *
 * <p>{@code status}: {@code OK} (values available), {@code MISSING} (source answered without
 * usable data), {@code DOWN} (source unreachable and nothing cached), {@code NO_SOURCE}
 * (this source does not publish the metric) or {@code INSUFFICIENT_SAMPLES} (series too short
 * for a percentile). {@code stale} marks real values whose refresh failed.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record MarketSectionView<T>(String status,
                                   boolean stale,
                                   String asOf,
                                   String tradeDate,
                                   String source,
                                   String error,
                                   T data) {

    public static final String STATUS_OK = "OK";
    public static final String STATUS_MISSING = "MISSING";
    public static final String STATUS_DOWN = "DOWN";
    public static final String STATUS_NO_SOURCE = "NO_SOURCE";
    public static final String STATUS_INSUFFICIENT_SAMPLES = "INSUFFICIENT_SAMPLES";

    public static <T> MarketSectionView<T> ok(T data, String asOf, String tradeDate, String source) {
        return new MarketSectionView<>(STATUS_OK, false, asOf, tradeDate, source, null, data);
    }

    public static <T> MarketSectionView<T> stale(T data, String asOf, String tradeDate, String source,
                                                 String error) {
        return new MarketSectionView<>(STATUS_OK, true, asOf, tradeDate, source, error, data);
    }

    public static <T> MarketSectionView<T> of(String status, T data, String asOf, String tradeDate,
                                              String source, String error) {
        return new MarketSectionView<>(status, false, asOf, tradeDate, source, error, data);
    }

    public static <T> MarketSectionView<T> down(String error, String source) {
        return new MarketSectionView<>(STATUS_DOWN, false, null, null, source, error, null);
    }
}
