package com.stockbuddy.core.quote.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Map;

/**
 * One daily bar. Every numeric field is a decimal string and stays {@code null}
 * when upstream omits it — never {@code 0}.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record KlinePoint(String date,
                         String open,
                         String high,
                         String low,
                         String close,
                         String volume,
                         String amount,
                         String changePct) {

    public static KlinePoint fromUpstream(Map<String, Object> map) {
        return new KlinePoint(
                text(map.get("date")),
                DecimalText.of(map.get("open")),
                DecimalText.of(map.get("high")),
                DecimalText.of(map.get("low")),
                DecimalText.of(map.get("close")),
                DecimalText.of(map.get("volume")),
                DecimalText.of(map.get("amount")),
                DecimalText.of(map.get("changePct")));
    }

    /** A bar without a date or a usable close is unusable and must be dropped. */
    public boolean complete() {
        return date != null && close != null;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }
}
