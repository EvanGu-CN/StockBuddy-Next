package com.stockbuddy.core.quote.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.stockbuddy.core.common.MarketValidator;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Public K-line series — this is the <em>only</em> shape written to
 * {@code sb2:k:{market}:{secid}:{range}}.
 *
 * <p>User-private overlays (price ladder, AI valuation band) never enter this record,
 * so a cache entry can be shared by every user without leaking anyone's levels.
 *
 * <p>{@code status}: {@code OK} (bars present), {@code MISSING} (upstream answered but has
 * no usable bar) or {@code DOWN} (upstream unreachable — never cached).
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record KlineSeries(String market,
                          String secid,
                          String currency,
                          String range,
                          String source,
                          String asOf,
                          String status,
                          List<KlinePoint> points) {

    public static final String STATUS_OK = "OK";
    public static final String STATUS_MISSING = "MISSING";
    public static final String STATUS_DOWN = "DOWN";

    public KlineSeries {
        points = points == null ? List.of() : List.copyOf(points);
    }

    public static KlineSeries fromUpstream(Map<String, Object> response, String market, String secid, String range) {
        Map<String, Object> payload = response == null ? Map.of() : response;
        List<KlinePoint> points = parsePoints(payload.get("points"));
        String status = points.isEmpty() ? STATUS_MISSING : STATUS_OK;
        return new KlineSeries(
                market,
                secid,
                text(payload.get("currency")) == null ? MarketValidator.currencyOf(market) : text(payload.get("currency")),
                range,
                text(payload.get("source")),
                text(payload.get("asOf")),
                status,
                points);
    }

    /** Upstream unavailable: an explicit empty, never-cached series. */
    public static KlineSeries down(String market, String secid, String range, String asOf) {
        return new KlineSeries(market, secid, MarketValidator.currencyOf(market), range,
                null, asOf, STATUS_DOWN, List.of());
    }

    public boolean cacheable() {
        return STATUS_OK.equals(status) && !points.isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static List<KlinePoint> parsePoints(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<KlinePoint> points = new ArrayList<>(list.size());
        for (Object element : list) {
            if (element instanceof Map<?, ?> map) {
                KlinePoint point = KlinePoint.fromUpstream((Map<String, Object>) map);
                if (point.complete()) {
                    points.add(point);
                }
            }
        }
        return points;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }
}
