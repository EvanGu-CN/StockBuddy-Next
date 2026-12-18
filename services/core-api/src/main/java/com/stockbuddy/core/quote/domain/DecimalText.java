package com.stockbuddy.core.quote.domain;

import java.math.BigDecimal;

/**
 * Normalises optional numeric payloads into plain decimal strings.
 *
 * <p>A value that is absent, blank or unparsable stays {@code null}: a broken bar is
 * never repaired with {@code 0}. Scientific notation is never emitted.
 */
final class DecimalText {

    private DecimalText() {
    }

    static String of(Object value) {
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
        if (text.isEmpty() || "-".equals(text) || "--".equals(text) || "None".equals(text)) {
            return null;
        }
        try {
            return new BigDecimal(text).toPlainString();
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
