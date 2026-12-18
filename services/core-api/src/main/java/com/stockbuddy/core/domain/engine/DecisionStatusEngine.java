package com.stockbuddy.core.domain.engine;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Objects;

/**
 * Server-side decision status and trading space (design doc §7.2, F-04).
 *
 * <p>Pure, deterministic and stateless: no clock, no I/O, no {@code double}. The old project
 * computed this in the browser ({@code list-ui.js}); moving it here keeps one single truth
 * for the list, the alert scanner and the AI context.
 *
 * <p>State machine order is fixed and each step short-circuits:
 *
 * <ol>
 *   <li>{@code INVALID} — price missing / ≤ 0;</li>
 *   <li>{@code UNCONFIGURED} — no buy and no sell level at all;</li>
 *   <li>{@code INVALID} — only one side configured;</li>
 *   <li>{@code INVALID} — a gap inside the enabled range (买N缺失 / 卖N缺失);</li>
 *   <li>{@code INVALID} — buy not strictly decreasing / sell not strictly increasing;</li>
 *   <li>{@code INVALID} — {@code buy1 >= sell1};</li>
 *   <li>{@code INVALID} — both sides triggered (overlapping band);</li>
 *   <li>{@code BUY_TRIGGERED(tier)} — deepest {@code price <= buy[tier]};</li>
 *   <li>{@code SELL_TRIGGERED(tier)} — deepest {@code price >= sell[tier]};</li>
 *   <li>{@code WAITING} — inside the band.</li>
 * </ol>
 */
@Component
public class DecisionStatusEngine {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    public DecisionStatus evaluate(DecisionInput input) {
        if (input == null) {
            return DecisionStatus.invalid("当前价缺失或非正", "缺少决策输入");
        }
        BigDecimal price = input.price();
        if (price == null || price.signum() <= 0) {
            return DecisionStatus.invalid("当前价缺失或非正", "当前价缺失或非正，不参与决策");
        }

        List<BigDecimal> buy = input.enabledBuy();
        List<BigDecimal> sell = input.enabledSell();
        boolean buyEmpty = buy.stream().allMatch(Objects::isNull);
        boolean sellEmpty = sell.stream().allMatch(Objects::isNull);

        if (buyEmpty && sellEmpty) {
            return DecisionStatus.unconfigured();
        }
        if (buyEmpty || sellEmpty) {
            return DecisionStatus.invalid("买入/卖出档位缺失",
                    buyEmpty ? "仅配置了卖出档位，缺少买入档位" : "仅配置了买入档位，缺少卖出档位");
        }

        for (int i = 0; i < buy.size(); i++) {
            if (buy.get(i) == null) {
                return DecisionStatus.invalid("买" + (i + 1) + "缺失", "启用的买入档位中间断档：买" + (i + 1) + "为空");
            }
        }
        for (int i = 0; i < sell.size(); i++) {
            if (sell.get(i) == null) {
                return DecisionStatus.invalid("卖" + (i + 1) + "缺失", "启用的卖出档位中间断档：卖" + (i + 1) + "为空");
            }
        }
        for (int i = 0; i < buy.size(); i++) {
            if (buy.get(i).signum() <= 0) {
                return DecisionStatus.invalid("买入档位必须为正", "买" + (i + 1) + "不是正数");
            }
        }
        for (int i = 0; i < sell.size(); i++) {
            if (sell.get(i).signum() <= 0) {
                return DecisionStatus.invalid("卖出档位必须为正", "卖" + (i + 1) + "不是正数");
            }
        }
        for (int i = 1; i < buy.size(); i++) {
            if (buy.get(i - 1).compareTo(buy.get(i)) <= 0) {
                return DecisionStatus.invalid("买入档位顺序错误",
                        "买入档位必须严格递减：买" + i + " > 买" + (i + 1));
            }
        }
        for (int i = 1; i < sell.size(); i++) {
            if (sell.get(i - 1).compareTo(sell.get(i)) >= 0) {
                return DecisionStatus.invalid("卖出档位顺序错误",
                        "卖出档位必须严格递增：卖" + i + " < 卖" + (i + 1));
            }
        }
        if (buy.get(0).compareTo(sell.get(0)) >= 0) {
            return DecisionStatus.invalid("买1应低于卖1",
                    "买1(" + buy.get(0).toPlainString() + ") 不低于 卖1(" + sell.get(0).toPlainString() + ")");
        }

        // deepest hit wins: level 1 is the shallowest, the last enabled level is the deepest
        int buyTier = deepestBuyHit(price, buy);
        int sellTier = deepestSellHit(price, sell);
        if (buyTier > 0 && sellTier > 0) {
            return DecisionStatus.invalid("买卖区间重叠", "同一价格同时命中买入档与卖出档");
        }

        TradingSpace space = TradingSpace.between(buy.get(0), sell.get(0), input.thresholds());
        BigDecimal aiGap = aiGapPct(price, input.weightedValue());

        if (buyTier > 0) {
            BigDecimal next = buyTier < buy.size() ? buy.get(buyTier) : sell.get(0);
            return new DecisionStatus(DecisionStatus.BUY_TRIGGERED, buyTier, "买" + buyTier + "已触发",
                    null, next, distancePct(next, price), buy.size() - buyTier, space, aiGap);
        }
        if (sellTier > 0) {
            BigDecimal next = sellTier < sell.size() ? sell.get(sellTier) : buy.get(0);
            return new DecisionStatus(DecisionStatus.SELL_TRIGGERED, sellTier, "卖" + sellTier + "已触发",
                    null, next, distancePct(next, price), sell.size() - sellTier, space, aiGap);
        }
        // waiting: the next actionable boundary going down is buy1, rank equals the whole buy ladder
        return new DecisionStatus(DecisionStatus.WAITING, null, "等待区", null,
                buy.get(0), distancePct(buy.get(0), price), buy.size(), space, aiGap);
    }

    private int deepestBuyHit(BigDecimal price, List<BigDecimal> buy) {
        for (int i = buy.size() - 1; i >= 0; i--) {
            if (price.compareTo(buy.get(i)) <= 0) {
                return i + 1;
            }
        }
        return 0;
    }

    private int deepestSellHit(BigDecimal price, List<BigDecimal> sell) {
        for (int i = sell.size() - 1; i >= 0; i--) {
            if (price.compareTo(sell.get(i)) >= 0) {
                return i + 1;
            }
        }
        return 0;
    }

    /**
     * {@code (next / price - 1) × 100}; positive = the boundary sits above the price.
     */
    private BigDecimal distancePct(BigDecimal next, BigDecimal price) {
        if (next == null) {
            return null;
        }
        return next.divide(price, 8, RoundingMode.HALF_UP)
                .subtract(BigDecimal.ONE)
                .multiply(HUNDRED)
                .setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * AI 折溢价: {@code (price - weighted) / weighted × 100}; positive = premium. A missing or
     * non-positive weighted value yields {@code null} instead of a fabricated number.
     */
    public BigDecimal aiGapPct(BigDecimal price, BigDecimal weightedValue) {
        if (price == null || weightedValue == null || weightedValue.signum() <= 0) {
            return null;
        }
        return price.subtract(weightedValue)
                .divide(weightedValue, 8, RoundingMode.HALF_UP)
                .multiply(HUNDRED)
                .setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * Blank or unparsable price text becomes {@code null} (never {@code 0}) so the state
     * machine answers {@code INVALID} instead of pretending the stock trades at zero.
     */
    public static BigDecimal decimal(String value) {
        if (value == null) {
            return null;
        }
        String text = value.trim();
        if (text.isEmpty() || "-".equals(text) || "--".equals(text) || "None".equals(text)) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
