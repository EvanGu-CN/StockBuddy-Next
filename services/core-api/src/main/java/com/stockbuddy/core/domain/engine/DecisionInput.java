package com.stockbuddy.core.domain.engine;

import com.stockbuddy.core.domain.entity.Stock;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Immutable input of one decision-status evaluation (design doc §7.2).
 *
 * <p>Prices are passed as the five stored buy/sell slots plus the user's enabled level
 * counts, so dormant prices beyond the enabled range never take part in the state machine.
 * A missing slot stays {@code null} — it is never replaced with {@code 0}.
 */
public record DecisionInput(
        BigDecimal price,
        int buyLevels,
        int sellLevels,
        List<BigDecimal> buyPrices,
        List<BigDecimal> sellPrices,
        BigDecimal weightedValue,
        TradingSpaceThresholds thresholds) {

    public DecisionInput {
        buyPrices = copy(buyPrices);
        sellPrices = copy(sellPrices);
        thresholds = thresholds == null ? TradingSpaceThresholds.DEFAULT : thresholds;
    }

    /**
     * Builds the input straight from a watchlist entity. Dynamic quote data is passed
     * separately: the ladder lives in the entity, the price never does.
     */
    public static DecisionInput of(Stock stock, BigDecimal price, BigDecimal weightedValue) {
        return of(stock, price, weightedValue, null);
    }

    public static DecisionInput of(Stock stock, BigDecimal price, BigDecimal weightedValue,
                                   TradingSpaceThresholds thresholds) {
        return new DecisionInput(
                price,
                stock.getBuyLevelsCount() == null ? 0 : stock.getBuyLevelsCount(),
                stock.getSellLevelsCount() == null ? 0 : stock.getSellLevelsCount(),
                Arrays.asList(stock.getBuyPrice1(), stock.getBuyPrice2(), stock.getBuyPrice3(),
                        stock.getBuyPrice4(), stock.getBuyPrice5()),
                Arrays.asList(stock.getSellPrice1(), stock.getSellPrice2(), stock.getSellPrice3(),
                        stock.getSellPrice4(), stock.getSellPrice5()),
                weightedValue,
                thresholds);
    }

    /**
     * Enabled buy slots in level order. A count outside 1..5 is clamped so a legacy row can
     * never blow up the engine.
     */
    public List<BigDecimal> enabledBuy() {
        return enabled(buyPrices, buyLevels);
    }

    public List<BigDecimal> enabledSell() {
        return enabled(sellPrices, sellLevels);
    }

    private static List<BigDecimal> enabled(List<BigDecimal> prices, int count) {
        int size = Math.min(5, Math.max(0, count));
        List<BigDecimal> slice = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            slice.add(i < prices.size() ? prices.get(i) : null);
        }
        return slice;
    }

    private static List<BigDecimal> copy(List<BigDecimal> values) {
        // List.copyOf rejects nulls, but a missing ladder slot must stay null on purpose
        return values == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(values));
    }
}
