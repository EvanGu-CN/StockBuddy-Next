package com.stockbuddy.core.domain.engine;

import java.math.BigDecimal;
import java.util.Locale;

/**
 * Algorithm parameters of the reference ladder (design doc §7.3 + appendix A).
 *
 * <p>Values come from {@code system_settings} with the documented bounds; a missing or
 * out-of-range row falls back to these defaults rather than silently distorting the ladder.
 */
public record LadderSettings(
        int staleDays,
        BigDecimal baseMarginPct,
        BigDecimal minGapPct,
        int maxSpread,
        BigDecimal uncertaintyExtraLow,
        BigDecimal uncertaintyExtraMedium,
        BigDecimal uncertaintyExtraHigh,
        boolean allowHighUncertainty,
        BigDecimal buyStepMinPct,
        BigDecimal buyStepMaxPct,
        BigDecimal sellStepMinPct,
        BigDecimal sellStepMaxPct,
        int buyCount,
        int sellCount) {

    public static final LadderSettings DEFAULT = new LadderSettings(
            90,
            new BigDecimal("10"),
            new BigDecimal("2"),
            6,
            BigDecimal.ZERO,
            new BigDecimal("3"),
            new BigDecimal("5"),
            true,
            new BigDecimal("6"),
            new BigDecimal("10"),
            new BigDecimal("8"),
            new BigDecimal("15"),
            5,
            5);

    /** Uncertainty surcharge on top of the base margin: LOW 0 / MEDIUM 3 / HIGH 5 by default. */
    public BigDecimal uncertaintyExtra(String uncertainty) {
        String key = uncertainty == null ? "" : uncertainty.trim().toUpperCase(Locale.ROOT);
        return switch (key) {
            case "HIGH" -> uncertaintyExtraHigh;
            case "MEDIUM" -> uncertaintyExtraMedium;
            default -> uncertaintyExtraLow;
        };
    }

    public boolean highUncertainty(String uncertainty) {
        return uncertainty != null && "HIGH".equalsIgnoreCase(uncertainty.trim());
    }

    public LadderSettings withCounts(int buy, int sell) {
        return new LadderSettings(staleDays, baseMarginPct, minGapPct, maxSpread, uncertaintyExtraLow,
                uncertaintyExtraMedium, uncertaintyExtraHigh, allowHighUncertainty,
                buyStepMinPct, buyStepMaxPct, sellStepMinPct, sellStepMaxPct, buy, sell);
    }

    public LadderSettings withAllowHighUncertainty(boolean allowed) {
        return new LadderSettings(staleDays, baseMarginPct, minGapPct, maxSpread, uncertaintyExtraLow,
                uncertaintyExtraMedium, uncertaintyExtraHigh, allowed,
                buyStepMinPct, buyStepMaxPct, sellStepMinPct, sellStepMaxPct, buyCount, sellCount);
    }
}
