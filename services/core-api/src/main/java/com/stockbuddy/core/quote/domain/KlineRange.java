package com.stockbuddy.core.quote.domain;

import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;

/**
 * K-line windows exposed to the UI. Only these three ranges are accepted — an
 * unknown value is a caller error, never silently coerced to a default.
 */
public enum KlineRange {

    ONE_YEAR("1y", 1),
    THREE_YEARS("3y", 3),
    FIVE_YEARS("5y", 5);

    private final String code;
    private final int years;

    KlineRange(String code, int years) {
        this.code = code;
        this.years = years;
    }

    public String code() {
        return code;
    }

    public int years() {
        return years;
    }

    public static KlineRange from(String value) {
        if (value == null || value.isBlank()) {
            return ONE_YEAR;
        }
        String normalized = value.trim();
        for (KlineRange range : values()) {
            if (range.code.equalsIgnoreCase(normalized)) {
                return range;
            }
        }
        throw new BusinessException(ErrorCode.VALIDATION_ERROR, "range 仅支持 1y / 3y / 5y");
    }
}
