package com.stockbuddy.core.domain.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * Fixed buy-in allocation ratios (percent) per enabled level count.
 * 1: [100], 2: [35,65], 3: [20,30,50], 4: [15,20,25,40], 5: [10,15,20,25,30]
 */
public final class AllocationPlanCalculator {

    private static final int[][] RATIOS = {
            {},
            {100},
            {35, 65},
            {20, 30, 50},
            {15, 20, 25, 40},
            {10, 15, 20, 25, 30}
    };

    private AllocationPlanCalculator() {
    }

    public static int[] ratios(int levels) {
        if (levels < 1 || levels > 5) {
            throw new IllegalArgumentException("levels must be between 1 and 5");
        }
        return RATIOS[levels].clone();
    }

    /**
     * Splits a total buy amount into per-level amounts. The last level absorbs rounding
     * residue so the sum always equals the requested total.
     */
    public static List<BigDecimal> allocate(BigDecimal totalAmount, int levels) {
        if (totalAmount == null || totalAmount.signum() <= 0) {
            throw new IllegalArgumentException("totalAmount must be positive");
        }
        int[] ratio = ratios(levels);
        BigDecimal hundred = BigDecimal.valueOf(100);
        List<BigDecimal> result = new ArrayList<>(levels);
        BigDecimal allocated = BigDecimal.ZERO;
        for (int i = 0; i < levels; i++) {
            BigDecimal amount;
            if (i == levels - 1) {
                amount = totalAmount.setScale(2, RoundingMode.HALF_UP).subtract(allocated);
            } else {
                amount = totalAmount.multiply(BigDecimal.valueOf(ratio[i]))
                        .divide(hundred, 2, RoundingMode.HALF_UP);
                allocated = allocated.add(amount);
            }
            result.add(amount);
        }
        return result;
    }
}
