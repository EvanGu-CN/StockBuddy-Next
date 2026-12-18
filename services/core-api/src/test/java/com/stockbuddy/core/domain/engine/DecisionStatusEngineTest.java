package com.stockbuddy.core.domain.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F-04 golden matrix: every branch of §7.2, deepest-tier penetration, boundary equality,
 * missing/blank prices and the four trading-space grades.
 */
class DecisionStatusEngineTest {

    private final DecisionStatusEngine engine = new DecisionStatusEngine();

    /** buy 55 / 50 / 45, sell 68 / 72 / 76 — a healthy 3+3 ladder. */
    private static final List<BigDecimal> BUY = List.of(bd("55"), bd("50"), bd("45"));
    private static final List<BigDecimal> SELL = List.of(bd("68"), bd("72"), bd("76"));

    static Stream<Arguments> stateMachineCases() {
        return Stream.of(
                // 1. price missing / non-positive
                Arguments.of("price null", null, 3, BUY, 3, SELL, "INVALID", null, "当前价缺失或非正"),
                Arguments.of("price zero", bd("0"), 3, BUY, 3, SELL, "INVALID", null, "当前价缺失或非正"),
                Arguments.of("price negative", bd("-1"), 3, BUY, 3, SELL, "INVALID", null, "当前价缺失或非正"),
                // 2. nothing configured at all
                Arguments.of("both sides empty", bd("60"), 0, List.of(), 0, List.of(),
                        "UNCONFIGURED", null, "待设价格计划"),
                // 3. one side missing
                Arguments.of("only buy", bd("60"), 3, BUY, 0, List.of(), "INVALID", null, "买入/卖出档位缺失"),
                Arguments.of("only sell", bd("60"), 0, List.of(), 3, SELL, "INVALID", null, "买入/卖出档位缺失"),
                // 4. gaps inside the enabled range
                Arguments.of("buy gap", bd("60"), 3, Arrays.asList(bd("55"), null, bd("45")), 3, SELL,
                        "INVALID", null, "买2缺失"),
                Arguments.of("sell gap", bd("60"), 3, BUY, 3, Arrays.asList(bd("68"), null, bd("76")),
                        "INVALID", null, "卖2缺失"),
                // 5. ordering
                Arguments.of("buy not decreasing", bd("60"), 3, List.of(bd("50"), bd("55"), bd("45")),
                        3, SELL, "INVALID", null, "买入档位顺序错误"),
                Arguments.of("sell not increasing", bd("60"), 3, BUY, 3, List.of(bd("68"), bd("68"), bd("76")),
                        "INVALID", null, "卖出档位顺序错误"),
                // 6. buy1 >= sell1
                Arguments.of("buy1 equals sell1", bd("60"), 1, List.of(bd("68")), 1, List.of(bd("68")),
                        "INVALID", null, "买1应低于卖1"),
                Arguments.of("buy1 above sell1", bd("60"), 1, List.of(bd("70")), 1, List.of(bd("68")),
                        "INVALID", null, "买1应低于卖1"),
                // 8. buy triggered, shallow and deep
                Arguments.of("price below buy1", bd("54"), 3, BUY, 3, SELL, "BUY_TRIGGERED", 1, "买1已触发"),
                Arguments.of("price equals buy2", bd("50"), 3, BUY, 3, SELL, "BUY_TRIGGERED", 2, "买2已触发"),
                Arguments.of("price below buy3", bd("40"), 3, BUY, 3, SELL, "BUY_TRIGGERED", 3, "买3已触发"),
                // 9. sell triggered, shallow and deep
                Arguments.of("price equals sell1", bd("68"), 3, BUY, 3, SELL, "SELL_TRIGGERED", 1, "卖1已触发"),
                Arguments.of("price above sell3", bd("90"), 3, BUY, 3, SELL, "SELL_TRIGGERED", 3, "卖3已触发"),
                // 10. waiting inside the band
                Arguments.of("price between buy1 and sell1", bd("60"), 3, BUY, 3, SELL, "WAITING", null, "等待区")
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stateMachineCases")
    void stateMachineFollowsTheDesignOrder(String name, BigDecimal price, int buyCount, List<BigDecimal> buy,
                                           int sellCount, List<BigDecimal> sell,
                                           String expectedZone, Integer expectedTier, String expectedLabel) {
        DecisionStatus status = engine.evaluate(input(price, buyCount, buy, sellCount, sell));

        assertThat(status.zone()).isEqualTo(expectedZone);
        assertThat(status.tier()).isEqualTo(expectedTier);
        assertThat(status.label()).isEqualTo(expectedLabel);
        if (!"INVALID".equals(expectedZone) && !"UNCONFIGURED".equals(expectedZone)) {
            assertThat(status.tradingSpace()).isNotNull();
        }
    }

    @Test
    void deepestTierWinsWhenSeveralBuyLevelsArePenetrated() {
        DecisionStatus status = engine.evaluate(input(bd("44"), 3, BUY, 3, SELL));

        assertThat(status.zone()).isEqualTo("BUY_TRIGGERED");
        assertThat(status.tier()).isEqualTo(3);
        // nothing deeper than buy3 -> the next boundary flips to sell1
        assertThat(status.nextPrice()).isEqualByComparingTo("68");
        assertThat(status.distancePct()).isEqualByComparingTo("54.55");
        // rank = buyCount - tier = 0, i.e. the most urgent row of this ladder
        assertThat(status.rank()).isZero();
    }

    @Test
    void distancePointsToTheNextDeeperLevelAndIsNegativeWhenGoingDown() {
        DecisionStatus status = engine.evaluate(input(bd("54"), 3, BUY, 3, SELL));

        assertThat(status.nextPrice()).isEqualByComparingTo("50");
        assertThat(status.distancePct()).isEqualByComparingTo("-7.41");
        assertThat(status.rank()).isEqualTo(2);
    }

    @Test
    void waitingDistanceIsMeasuredToBuy1AndRanksLastInTheBuyOrder() {
        DecisionStatus status = engine.evaluate(input(bd("60"), 3, BUY, 3, SELL));

        assertThat(status.zone()).isEqualTo("WAITING");
        assertThat(status.nextPrice()).isEqualByComparingTo("55");
        assertThat(status.distancePct()).isEqualByComparingTo("-8.33");
        assertThat(status.rank()).isEqualTo(3);
    }

    @Test
    void sellRankMirrorsTheSellLadder() {
        DecisionStatus status = engine.evaluate(input(bd("68"), 3, BUY, 3, SELL));

        assertThat(status.zone()).isEqualTo("SELL_TRIGGERED");
        assertThat(status.tier()).isEqualTo(1);
        assertThat(status.nextPrice()).isEqualByComparingTo("72");
        assertThat(status.rank()).isEqualTo(2);
    }

    @Test
    void anOverlappingBandIsRejectedThroughTheBuy1Sell1Guard() {
        // buy1 below sell1 is guaranteed first, so a both-triggered band can only be reached
        // by violating that guard: it is reported there, with an explicit overlap reason.
        DecisionStatus status = engine.evaluate(input(bd("60"), 2, List.of(bd("68"), bd("60")),
                2, List.of(bd("68"), bd("72"))));

        assertThat(status.zone()).isEqualTo("INVALID");
        assertThat(status.reason()).contains("买1").contains("卖1");
    }

    @Test
    void blankAndUnparsablePriceTextBecomesInvalidInsteadOfZero() {
        assertThat(DecisionStatusEngine.decimal("   ")).isNull();
        assertThat(DecisionStatusEngine.decimal("--")).isNull();
        assertThat(DecisionStatusEngine.decimal("abc")).isNull();
        assertThat(DecisionStatusEngine.decimal(" 60.50 ")).isEqualByComparingTo("60.50");

        DecisionStatus status = engine.evaluate(input(DecisionStatusEngine.decimal(" "), 3, BUY, 3, SELL));
        assertThat(status.zone()).isEqualTo("INVALID");
        assertThat(status.label()).isEqualTo("当前价缺失或非正");
    }

    @Test
    void dormantLevelsBeyondTheEnabledCountAreIgnored() {
        // buy4 = 100 would break the ordering, but only 3 levels are enabled
        DecisionStatus status = engine.evaluate(input(bd("60"), 3,
                Arrays.asList(bd("55"), bd("50"), bd("45"), bd("100")), 3, SELL));

        assertThat(status.zone()).isEqualTo("WAITING");
    }

    @Test
    void tradingSpaceGradesFollowTheDefaultThresholds() {
        assertThat(space("100", "119.99").level()).isEqualTo("LOW");
        assertThat(space("100", "119.99").label()).isEqualTo("空间不足");
        assertThat(space("100", "120").level()).isEqualTo("NORMAL");
        assertThat(space("100", "130").level()).isEqualTo("NORMAL");
        assertThat(space("100", "130.01").level()).isEqualTo("AMPLE");
        assertThat(space("100", "150").level()).isEqualTo("AMPLE");
        assertThat(space("100", "150.01").level()).isEqualTo("CHECK");
        assertThat(space("100", "150.01").label()).isEqualTo("检查跨度");
        assertThat(space("100", "150.01").hint()).contains("超过 50.0%");
    }

    @Test
    void tradingSpaceHonoursUserThresholds() {
        TradingSpaceThresholds custom = TradingSpaceThresholds.of(bd("10"), bd("15"), bd("20"));
        TradingSpace space = TradingSpace.between(bd("100"), bd("112"), custom);

        assertThat(space.spacePct()).isEqualByComparingTo("12.00");
        assertThat(space.level()).isEqualTo("NORMAL");

        TradingSpace zero = TradingSpace.between(bd("100"), bd("105"), custom);
        assertThat(zero.level()).isEqualTo("LOW");
    }

    @Test
    void tradingSpaceIsNullWithAHintWhenTheLadderCannotExpressIt() {
        TradingSpace missing = TradingSpace.between(null, bd("68"), TradingSpaceThresholds.DEFAULT);
        assertThat(missing.spacePct()).isNull();
        assertThat(missing.level()).isNull();
        assertThat(missing.hint()).contains("缺失");

        TradingSpace inverted = TradingSpace.between(bd("70"), bd("68"), TradingSpaceThresholds.DEFAULT);
        assertThat(inverted.spacePct()).isNull();
        assertThat(inverted.hint()).contains("倒挂");
    }

    @Test
    void thresholdOverrideValidationRejectsSwappedOrOverPreciseTriples() {
        assertThatThrownBy(() -> TradingSpaceThresholds.of(bd("30"), bd("20"), bd("50")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("threshold1 < threshold2 < threshold3");
        assertThatThrownBy(() -> TradingSpaceThresholds.of(bd("20"), bd("30"), bd("1001")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("0 ~ 1000");
        assertThatThrownBy(() -> TradingSpaceThresholds.of(bd("-1"), bd("30"), bd("50")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TradingSpaceThresholds.of(bd("20.55"), bd("30"), bd("50")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("一位小数");
        assertThatThrownBy(() -> TradingSpaceThresholds.of(null, bd("30"), bd("50")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aiGapIsPremiumPositiveAndDiscountNegative() {
        assertThat(engine.aiGapPct(bd("110"), bd("100"))).isEqualByComparingTo("10.00");
        assertThat(engine.aiGapPct(bd("90"), bd("100"))).isEqualByComparingTo("-10.00");
        assertThat(engine.aiGapPct(bd("90"), null)).isNull();
        assertThat(engine.aiGapPct(bd("90"), bd("0"))).isNull();

        DecisionStatus status = engine.evaluate(new DecisionInput(bd("60"), 3, 3, BUY, SELL, bd("50"), null));
        assertThat(status.aiGapPct()).isEqualByComparingTo("20.00");
    }

    // ------------------------------------------------------------------ helpers

    private TradingSpace space(String buy1, String sell1) {
        return TradingSpace.between(bd(buy1), bd(sell1), TradingSpaceThresholds.DEFAULT);
    }

    private DecisionInput input(BigDecimal price, int buyCount, List<BigDecimal> buy,
                                int sellCount, List<BigDecimal> sell) {
        return new DecisionInput(price, buyCount, sellCount, buy, sell, null, null);
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }
}
