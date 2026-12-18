package com.stockbuddy.core.domain.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 买卖空间: {@code (sell1 / buy1 - 1) × 100}, graded against the user thresholds.
 *
 * <p>{@code null} space means the ladder cannot express a space at all (a side is missing or
 * {@code buy1 >= sell1}); in that case {@code hint} explains why and no grade is produced —
 * the engine never approximates a missing ladder into a number.
 */
public record TradingSpace(BigDecimal spacePct, String level, String label, String hint) {

    public static final String LOW = "LOW";
    public static final String NORMAL = "NORMAL";
    public static final String AMPLE = "AMPLE";
    public static final String CHECK = "CHECK";

    public static TradingSpace missing(String hint) {
        return new TradingSpace(null, null, null, hint);
    }

    public static TradingSpace between(BigDecimal buy1, BigDecimal sell1, TradingSpaceThresholds thresholds) {
        if (buy1 == null || sell1 == null) {
            return missing("买入或卖出档位缺失，无法计算买卖空间");
        }
        if (buy1.signum() <= 0 || sell1.signum() <= 0) {
            return missing("买卖档位必须为正数");
        }
        if (buy1.compareTo(sell1) >= 0) {
            return missing("买1应低于卖1，档位倒挂无法计算买卖空间");
        }
        BigDecimal pct = sell1.divide(buy1, 8, RoundingMode.HALF_UP)
                .subtract(BigDecimal.ONE)
                .multiply(BigDecimal.valueOf(100))
                .setScale(2, RoundingMode.HALF_UP);
        TradingSpaceThresholds t = thresholds == null ? TradingSpaceThresholds.DEFAULT : thresholds;
        if (pct.compareTo(t.low()) < 0) {
            return new TradingSpace(pct, LOW, "空间不足", null);
        }
        if (pct.compareTo(t.normal()) <= 0) {
            return new TradingSpace(pct, NORMAL, "空间合理", null);
        }
        if (pct.compareTo(t.ample()) <= 0) {
            return new TradingSpace(pct, AMPLE, "空间充足", null);
        }
        return new TradingSpace(pct, CHECK, "检查跨度", "买卖跨度超过 " + t.ample().toPlainString() + "%，请检查档位是否过宽");
    }
}
