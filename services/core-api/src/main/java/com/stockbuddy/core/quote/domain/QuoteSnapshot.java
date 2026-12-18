package com.stockbuddy.core.quote.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.Map;

/**
 * One normalised quote snapshot.
 *
 * <p>Every numeric member is a <em>decimal string</em> (never {@code double}) and stays
 * {@code null} when upstream does not provide it — a missing value is never turned into
 * {@code 0}. {@link JsonInclude.Include#ALWAYS} keeps those nulls visible in JSON so the
 * frontend can render {@code —} instead of a fabricated number.
 *
 * <p>{@code stale=true} means the value is the last known good snapshot served while the
 * upstream chain is unavailable.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record QuoteSnapshot(
        String market,
        String secid,
        String currency,
        String name,
        String last,
        String prevClose,
        String change,
        String changePct,
        String open,
        String high,
        String low,
        String pe,
        String pb,
        String marketCap,
        String floatMarketCap,
        String dividendYield,
        String turnoverRate,
        String source,
        String asOf,
        boolean stale,
        String error) {

    public static QuoteSnapshot fromUpstream(Map<String, Object> map) {
        return new QuoteSnapshot(
                text(map.get("market")),
                text(map.get("secid")),
                text(map.get("currency")),
                text(map.get("name")),
                decimal(map.get("last")),
                decimal(map.get("prevClose")),
                decimal(map.get("change")),
                decimal(map.get("changePct")),
                decimal(map.get("open")),
                decimal(map.get("high")),
                decimal(map.get("low")),
                decimal(map.get("pe")),
                decimal(map.get("pb")),
                decimal(map.get("marketCap")),
                decimal(map.get("floatMarketCap")),
                decimal(map.get("dividendYield")),
                decimal(map.get("turnoverRate")),
                text(map.get("source")),
                text(map.get("asOf")),
                Boolean.TRUE.equals(map.get("stale")),
                text(map.get("error")));
    }

    public static QuoteSnapshot unavailable(QuoteTarget target, String asOf) {
        return new QuoteSnapshot(target.market(), target.secid(),
                "A_SHARE".equals(target.market()) ? "CNY" : "HKD",
                null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, asOf, false, "quote_unavailable");
    }

    public QuoteSnapshot asStale() {
        return stale ? this : new QuoteSnapshot(market, secid, currency, name, last, prevClose,
                change, changePct, open, high, low, pe, pb, marketCap, floatMarketCap, dividendYield,
                turnoverRate, source, asOf, true, error);
    }

    public boolean priced() {
        return last != null;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal.toPlainString();
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString()).toPlainString();
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() || "-".equals(text) ? null : text;
    }

    /**
     * Normalises a numeric value through {@link BigDecimal}: plain decimal notation only
     * (never scientific notation), and an unparsable value becomes {@code null} instead of
     * a silently wrong number.
     */
    private static String decimal(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal bigDecimal) {
            return bigDecimal.toPlainString();
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty() || "-".equals(text) || "--".equals(text)) {
            return null;
        }
        try {
            return new BigDecimal(text).toPlainString();
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
