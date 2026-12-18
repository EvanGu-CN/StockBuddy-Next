package com.stockbuddy.core.domain.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * User-overridable thresholds for the buy/sell trading space (design doc §7.2).
 *
 * <p>System default is {@code 20 / 30 / 50}; a user override must respect
 * {@code 0 <= t1 < t2 < t3 <= 1000} with at most one decimal place, so a swapped or
 * negative triple is rejected instead of silently producing a meaningless grade.
 */
public record TradingSpaceThresholds(BigDecimal low, BigDecimal normal, BigDecimal ample) {

    private static final BigDecimal MIN = BigDecimal.ZERO;
    private static final BigDecimal MAX = new BigDecimal("1000");

    public static final TradingSpaceThresholds DEFAULT =
            new TradingSpaceThresholds(new BigDecimal("20.0"), new BigDecimal("30.0"), new BigDecimal("50.0"));

    public TradingSpaceThresholds {
        low = normalise(low, "threshold1");
        normal = normalise(normal, "threshold2");
        ample = normalise(ample, "threshold3");
        if (low.compareTo(MIN) < 0 || ample.compareTo(MAX) > 0) {
            throw new IllegalArgumentException("买卖空间阈值必须在 0 ~ 1000 之间");
        }
        if (low.compareTo(normal) >= 0 || normal.compareTo(ample) >= 0) {
            throw new IllegalArgumentException("买卖空间阈值必须满足 threshold1 < threshold2 < threshold3");
        }
    }

    /**
     * Validating factory for a user override. All three thresholds are required: a partial
     * payload is rejected so a half-configured grade can never reach the list.
     */
    public static TradingSpaceThresholds of(BigDecimal low, BigDecimal normal, BigDecimal ample) {
        return new TradingSpaceThresholds(low, normal, ample);
    }

    private static BigDecimal normalise(BigDecimal value, String field) {
        if (value == null) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
        if (value.stripTrailingZeros().scale() > 1) {
            throw new IllegalArgumentException(field + " 最多保留一位小数");
        }
        return value.setScale(1, RoundingMode.HALF_UP);
    }
}
