package com.stockbuddy.core.domain.engine;

import com.stockbuddy.core.common.MarketValidator;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic, read-only reference ladder derived from the AI three-scenario valuation
 * (design doc §7.3, F-05).
 *
 * <p>This replaces the previous fixed-3% placeholder. The nine steps of §7.3 are applied in
 * order and every failure short-circuits with an explicit reject code — the engine never
 * forces a ladder out of an incomplete, stale, over-wide or contradictory valuation.
 *
 * <p>All arithmetic is {@link BigDecimal}; the double seed inside {@link #nthRoot} only feeds
 * a Newton iteration that immediately refines in BigDecimal and never reaches a result.
 *
 * <p>Nothing here writes {@code stocks}: applying a ladder stays an explicit user action.
 */
@Component
public class ReferenceLadderEngine {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal TEN_PCT_UP = new BigDecimal("1.10");
    private static final BigDecimal WIDTH_LIMIT = BigDecimal.ONE;
    private static final BigDecimal MAX_MARGIN_PCT = new BigDecimal("90");
    private static final MathContext MC = new MathContext(20, RoundingMode.HALF_UP);
    private static final BigDecimal CONVERGENCE = new BigDecimal("1E-18");
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    // ------------------------------------------------------------------ contract

    /**
     * One scenario band. A valuation that only carries a point estimate (the Phase B pipeline
     * emits {@code value} without low/high) degrades to {@code low = mid = high}; the quality
     * gates still run, so a degenerate band can never masquerade as a wide one.
     */
    public record Scenario(BigDecimal low, BigDecimal mid, BigDecimal high) {

        public static Scenario point(BigDecimal value) {
            return value == null ? null : new Scenario(value, value, value);
        }

        public boolean complete() {
            return low != null && mid != null && high != null;
        }

        public boolean positive() {
            return complete() && low.signum() > 0 && mid.signum() > 0 && high.signum() > 0;
        }

        public boolean ordered() {
            return complete() && low.compareTo(mid) <= 0 && mid.compareTo(high) <= 0;
        }
    }

    public record LadderRequest(
            String market,
            String currency,
            BigDecimal weightedValue,
            String uncertainty,
            Scenario bear,
            Scenario base,
            Scenario bull,
            LocalDate dataAsOf,
            LocalDate today,
            BigDecimal currentPrice,
            int buyCount,
            int sellCount,
            LadderSettings settings) {

        public LadderRequest {
            settings = settings == null ? LadderSettings.DEFAULT : settings;
        }

        public LadderRequest withCounts(int buy, int sell) {
            return new LadderRequest(market, currency, weightedValue, uncertainty, bear, base, bull,
                    dataAsOf, today, currentPrice, buy, sell, settings);
        }
    }

    public record LadderTier(int tier, BigDecimal price, String basis) {
    }

    public record LadderResult(
            boolean derivable,
            String rejectCode,
            List<String> reasons,
            BigDecimal buyAnchor,
            BigDecimal sellAnchor,
            BigDecimal buyStepPct,
            BigDecimal sellStepPct,
            List<LadderTier> buy,
            List<LadderTier> sell,
            String tickRule,
            String pricePosition,
            List<String> notes) {

        public LadderResult {
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
            buy = buy == null ? List.of() : List.copyOf(buy);
            sell = sell == null ? List.of() : List.copyOf(sell);
            notes = notes == null ? List.of() : List.copyOf(notes);
        }

        public static LadderResult rejected(String code, List<String> reasons) {
            return new LadderResult(false, code, reasons, null, null, null, null,
                    List.of(), List.of(), null, null, List.of());
        }

        public List<BigDecimal> buyPrices() {
            return buy.stream().map(LadderTier::price).toList();
        }

        public List<BigDecimal> sellPrices() {
            return sell.stream().map(LadderTier::price).toList();
        }

        public BigDecimal buy1() {
            return buy.isEmpty() ? null : buy.get(0).price();
        }

        public BigDecimal sell1() {
            return sell.isEmpty() ? null : sell.get(0).price();
        }
    }

    // Reject codes, stable enough for the API and the golden fixtures.
    public static final String SCENARIO_MISSING = "SCENARIO_MISSING";
    public static final String SCENARIO_ORDER_INVALID = "SCENARIO_ORDER_INVALID";
    public static final String STALE = "STALE";
    public static final String WIDTH_TOO_WIDE = "WIDTH_TOO_WIDE";
    public static final String SPREAD_TOO_WIDE = "SPREAD_TOO_WIDE";
    public static final String HIGH_UNCERTAINTY_BLOCKED = "HIGH_UNCERTAINTY_BLOCKED";
    public static final String CURRENCY_MISMATCH = "CURRENCY_MISMATCH";
    public static final String WEIGHTED_INVALID = "WEIGHTED_INVALID";
    public static final String ANCHOR_INVALID = "ANCHOR_INVALID";

    // ------------------------------------------------------------------ algorithm

    public LadderResult derive(LadderRequest request) {
        if (request == null) {
            return LadderResult.rejected(SCENARIO_MISSING, List.of("缺少参考分档输入"));
        }
        LadderSettings settings = request.settings();

        // step 1: admission — market/currency and weighted value must describe the same entity
        if (!MarketValidator.A_SHARE.equals(request.market())
                && !MarketValidator.HK_STOCK.equals(request.market())) {
            return LadderResult.rejected(CURRENCY_MISMATCH, List.of("不支持的市场类型: " + request.market()));
        }
        String expectedCurrency = MarketValidator.currencyOf(request.market());
        if (request.currency() != null && !expectedCurrency.equals(request.currency())) {
            return LadderResult.rejected(CURRENCY_MISMATCH,
                    List.of(request.market() + " 必须使用 " + expectedCurrency + "，实际为 " + request.currency()));
        }
        BigDecimal weighted = request.weightedValue();
        if (weighted == null || weighted.signum() <= 0) {
            return LadderResult.rejected(WEIGHTED_INVALID, List.of("加权现值缺失或非正，无法推导参考分档"));
        }

        // step 2: scenario completeness and ordering
        Scenario bear = request.bear();
        Scenario base = request.base();
        Scenario bull = request.bull();
        List<String> missing = new ArrayList<>();
        if (bear == null || !bear.complete()) {
            missing.add("bear 情景缺少 low/mid/high");
        }
        if (base == null || !base.complete()) {
            missing.add("base 情景缺少 low/mid/high");
        }
        if (bull == null || !bull.complete()) {
            missing.add("bull 情景缺少 low/mid/high");
        }
        if (!missing.isEmpty()) {
            return LadderResult.rejected(SCENARIO_MISSING, missing);
        }
        List<String> orderIssues = new ArrayList<>();
        for (String name : List.of("bear", "base", "bull")) {
            Scenario scenario = scenarioOf(request, name);
            if (!scenario.positive()) {
                orderIssues.add(name + " 情景必须全部为正数");
            } else if (!scenario.ordered()) {
                orderIssues.add(name + " 情景必须满足 low <= mid <= high");
            }
        }
        if (orderIssues.isEmpty()) {
            if (bear.mid().compareTo(base.mid()) >= 0) {
                orderIssues.add("bear.mid 必须小于 base.mid");
            }
            if (base.mid().compareTo(bull.mid()) >= 0) {
                orderIssues.add("base.mid 必须小于 bull.mid");
            }
            if (bear.high().compareTo(base.mid()) > 0) {
                orderIssues.add("bear.high 不得高于 base.mid");
            }
            if (base.mid().compareTo(bull.low()) > 0) {
                orderIssues.add("base.mid 不得高于 bull.low");
            }
        }
        if (!orderIssues.isEmpty()) {
            return LadderResult.rejected(SCENARIO_ORDER_INVALID, orderIssues);
        }

        // step 3: freshness
        LocalDate today = request.today() == null ? LocalDate.now(ZONE) : request.today();
        if (request.dataAsOf() == null) {
            return LadderResult.rejected(STALE, List.of("缺少估值生成日，无法判定新鲜度"));
        }
        if (request.dataAsOf().isAfter(today)) {
            return LadderResult.rejected(STALE,
                    List.of("估值生成日 " + request.dataAsOf() + " 晚于当前日期 " + today));
        }
        long ageDays = ChronoUnit.DAYS.between(request.dataAsOf(), today);
        if (ageDays > settings.staleDays()) {
            return LadderResult.rejected(STALE, List.of("估值已过期 " + ageDays + " 天，超过 "
                    + settings.staleDays() + " 天阈值"));
        }

        // step 4: quality gates
        List<String> quality = new ArrayList<>();
        for (String name : List.of("bear", "base", "bull")) {
            Scenario scenario = scenarioOf(request, name);
            BigDecimal width = scenario.high().subtract(scenario.low())
                    .divide(scenario.mid(), MC);
            if (width.compareTo(WIDTH_LIMIT) > 0) {
                quality.add(name + " 情景区间宽度 " + width.setScale(2, RoundingMode.HALF_UP)
                        + " 超过 1.0");
            }
        }
        if (!quality.isEmpty()) {
            return LadderResult.rejected(WIDTH_TOO_WIDE, quality);
        }
        BigDecimal spread = bull.high().divide(bear.low(), MC);
        if (spread.compareTo(BigDecimal.valueOf(settings.maxSpread())) > 0) {
            return LadderResult.rejected(SPREAD_TOO_WIDE, List.of("bull.high / bear.low = "
                    + spread.setScale(2, RoundingMode.HALF_UP) + " 超过 " + settings.maxSpread()));
        }
        if (settings.highUncertainty(request.uncertainty()) && !settings.allowHighUncertainty()) {
            return LadderResult.rejected(HIGH_UNCERTAINTY_BLOCKED,
                    List.of("当前估值不确定性为 HIGH，系统配置不允许高不确定性推导演示档位"));
        }

        // step 5/6: anchors
        BigDecimal marginPct = settings.baseMarginPct().add(settings.uncertaintyExtra(request.uncertainty()));
        if (marginPct.compareTo(MAX_MARGIN_PCT) > 0) {
            marginPct = MAX_MARGIN_PCT;
        }
        BigDecimal margin = marginPct.divide(HUNDRED, 8, RoundingMode.HALF_UP);
        BigDecimal buyAnchorRaw = weighted.multiply(BigDecimal.ONE.subtract(margin));
        BigDecimal buyAnchor = buyAnchorRaw.min(base.mid());
        BigDecimal sellAnchor = base.high().max(weighted.multiply(TEN_PCT_UP));

        if (buyAnchor.signum() <= 0) {
            return LadderResult.rejected(ANCHOR_INVALID, List.of("买入锚必须为正数"));
        }
        if (buyAnchor.compareTo(sellAnchor) >= 0) {
            return LadderResult.rejected(ANCHOR_INVALID, List.of("买入锚 " + buyAnchor.toPlainString()
                    + " 不低于卖出锚 " + sellAnchor.toPlainString() + "，无法形成买卖区间"));
        }

        // step 7/8: geometric steps clamped into the design ranges, then exchange ticks
        int buyCount = clampCount(request.buyCount());
        int sellCount = clampCount(request.sellCount());
        BigDecimal buyStep = clampStep(naturalStep(buyAnchor, bear.low(), buyCount),
                settings.buyStepMinPct(), settings.buyStepMaxPct());
        BigDecimal sellStep = clampStep(naturalStep(sellAnchor, bull.high(), sellCount),
                settings.sellStepMinPct(), settings.sellStepMaxPct());

        String tickRule = MarketValidator.A_SHARE.equals(request.market())
                ? "A_SHARE_0.01"
                : "HKEX_TICK_BAND";
        List<LadderTier> buy = buildBuy(buyAnchor, buyCount, buyStep, settings.minGapPct(), request.market());
        List<LadderTier> sell = buildSell(sellAnchor, sellCount, sellStep, settings.minGapPct(), request.market());
        if (buy == null || sell == null) {
            return LadderResult.rejected(ANCHOR_INVALID, List.of("价格过低或跳价过大，无法生成完整档位"));
        }
        if (buy.get(0).price().compareTo(sell.get(0).price()) >= 0) {
            return LadderResult.rejected(ANCHOR_INVALID,
                    List.of("取整后买1 不低于卖1，拒绝输出倒挂档位"));
        }

        // step 9: output
        String position = pricePosition(request.currentPrice(), buy.get(0).price(), sell.get(0).price());
        List<String> notes = new ArrayList<>();
        notes.add("买入锚 = min(加权现值 × (1 - 保证金率), base.mid)，卖出锚 = max(base.high, 加权现值 × 1.10)");
        notes.add("保证金率 = 基础 " + settings.baseMarginPct().toPlainString() + "% + 不确定性附加 "
                + settings.uncertaintyExtra(request.uncertainty()).toPlainString() + "%（"
                + (request.uncertainty() == null ? "未标注" : request.uncertainty()) + "）");
        notes.add("买档步长 " + buyStep.toPlainString() + "%（夹紧 6%~10%），卖档步长 "
                + sellStep.toPlainString() + "%（夹紧 8%~15%），相邻最小间距 "
                + settings.minGapPct().toPlainString() + "%");
        notes.add(MarketValidator.A_SHARE.equals(request.market())
                ? "A 股统一 0.01 元跳价：买档向下取整、卖档向上取整"
                : "港股按 HKEX 11 档价位表跳价：买档向下取整、卖档向上取整，并按最小跳价强制错开");
        notes.add("参考分档为只读推导，不会自动写入买卖档位");

        return new LadderResult(true, null, List.of(), buyAnchor, sellAnchor, buyStep, sellStep,
                buy, sell, tickRule, position, notes);
    }

    private Scenario scenarioOf(LadderRequest request, String name) {
        return switch (name) {
            case "bear" -> request.bear();
            case "base" -> request.base();
            default -> request.bull();
        };
    }

    private int clampCount(int count) {
        return Math.min(5, Math.max(1, count));
    }

    /**
     * Geometric distance from the anchor to the scenario tail, expressed as a per-level
     * percentage over {@code count - 1} intervals. A tail on the wrong side of the anchor
     * yields a negative step, which is then clamped to the design range.
     */
    private BigDecimal naturalStep(BigDecimal anchor, BigDecimal tail, int count) {
        if (count <= 1) {
            return BigDecimal.ZERO;
        }
        BigDecimal ratio = nthRoot(tail.divide(anchor, MC), count - 1);
        return BigDecimal.ONE.subtract(ratio).multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP);
    }

    private BigDecimal clampStep(BigDecimal stepPct, BigDecimal min, BigDecimal max) {
        if (stepPct.compareTo(min) < 0) {
            stepPct = min;
        }
        if (stepPct.compareTo(max) > 0) {
            stepPct = max;
        }
        return stepPct.setScale(2, RoundingMode.HALF_UP);
    }

    private List<LadderTier> buildBuy(BigDecimal anchor, int count, BigDecimal stepPct,
                                      BigDecimal minGapPct, String market) {
        BigDecimal step = stepPct.divide(HUNDRED, 8, RoundingMode.HALF_UP);
        BigDecimal minGap = minGapPct.divide(HUNDRED, 8, RoundingMode.HALF_UP);
        List<LadderTier> tiers = new ArrayList<>(count);
        BigDecimal previous = roundToTick(anchor, market, RoundingMode.FLOOR);
        if (previous.signum() <= 0) {
            return null;
        }
        tiers.add(new LadderTier(1, previous, "买入锚点：min(加权现值×(1-保证金), base.mid)"));
        for (int i = 2; i <= count; i++) {
            BigDecimal raw = previous.multiply(BigDecimal.ONE.subtract(step));
            BigDecimal floorGap = previous.multiply(BigDecimal.ONE.subtract(minGap));
            if (raw.compareTo(floorGap) > 0) {
                raw = floorGap;
            }
            BigDecimal level = roundToTick(raw, market, RoundingMode.FLOOR);
            if (level.compareTo(previous) >= 0) {
                level = previous.subtract(tickSize(market, previous));
            }
            if (level.signum() <= 0) {
                return null;
            }
            tiers.add(new LadderTier(i, level, "较买" + (i - 1) + " 下移 " + stepPct.toPlainString() + "%"));
            previous = level;
        }
        return tiers;
    }

    private List<LadderTier> buildSell(BigDecimal anchor, int count, BigDecimal stepPct,
                                       BigDecimal minGapPct, String market) {
        BigDecimal step = stepPct.divide(HUNDRED, 8, RoundingMode.HALF_UP);
        BigDecimal minGap = minGapPct.divide(HUNDRED, 8, RoundingMode.HALF_UP);
        List<LadderTier> tiers = new ArrayList<>(count);
        BigDecimal previous = roundToTick(anchor, market, RoundingMode.CEILING);
        if (previous.signum() <= 0) {
            return null;
        }
        tiers.add(new LadderTier(1, previous, "卖出锚点：max(base.high, 加权现值×1.10)"));
        for (int i = 2; i <= count; i++) {
            BigDecimal raw = previous.multiply(BigDecimal.ONE.add(step));
            BigDecimal ceilingGap = previous.multiply(BigDecimal.ONE.add(minGap));
            if (raw.compareTo(ceilingGap) < 0) {
                raw = ceilingGap;
            }
            BigDecimal level = roundToTick(raw, market, RoundingMode.CEILING);
            if (level.compareTo(previous) <= 0) {
                level = previous.add(tickSize(market, previous));
            }
            tiers.add(new LadderTier(i, level, "较卖" + (i - 1) + " 上移 " + stepPct.toPlainString() + "%"));
            previous = level;
        }
        return tiers;
    }

    private String pricePosition(BigDecimal currentPrice, BigDecimal buy1, BigDecimal sell1) {
        if (currentPrice == null || currentPrice.signum() <= 0) {
            return null;
        }
        if (currentPrice.compareTo(sell1) >= 0) {
            return "above_sell1";
        }
        if (currentPrice.compareTo(buy1) <= 0) {
            return "in_buy_zone";
        }
        return "waiting";
    }

    /**
     * {@code n}-th root refined by Newton iteration in BigDecimal. The double value is only a
     * seed: every iteration and the returned result use {@link MathContext#DECIMAL64}-scale
     * precision, so no monetary amount ever depends on binary floating point.
     */
    static BigDecimal nthRoot(BigDecimal value, int n) {
        if (n <= 1) {
            return value;
        }
        if (value.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal x = BigDecimal.valueOf(Math.pow(value.doubleValue(), 1.0 / n));
        if (x.signum() <= 0) {
            x = BigDecimal.ONE;
        }
        BigDecimal nMinusOne = BigDecimal.valueOf(n - 1);
        BigDecimal nValue = BigDecimal.valueOf(n);
        for (int i = 0; i < 60; i++) {
            BigDecimal denominator = x.pow(n - 1, MC);
            BigDecimal next = x.multiply(nMinusOne, MC).add(value.divide(denominator, MC), MC)
                    .divide(nValue, MC);
            if (next.subtract(x).abs().compareTo(CONVERGENCE) < 0) {
                return next;
            }
            x = next;
        }
        return x;
    }

    private record TickBand(BigDecimal upperExclusive, BigDecimal tick) {
    }

    private static final List<TickBand> HK_TICK_BANDS = List.of(
            new TickBand(new BigDecimal("0.25"), new BigDecimal("0.001")),
            new TickBand(new BigDecimal("0.5"), new BigDecimal("0.005")),
            new TickBand(new BigDecimal("10"), new BigDecimal("0.01")),
            new TickBand(new BigDecimal("20"), new BigDecimal("0.02")),
            new TickBand(new BigDecimal("100"), new BigDecimal("0.05")),
            new TickBand(new BigDecimal("200"), new BigDecimal("0.1")),
            new TickBand(new BigDecimal("500"), new BigDecimal("0.2")),
            new TickBand(new BigDecimal("1000"), new BigDecimal("0.5")),
            new TickBand(new BigDecimal("2000"), BigDecimal.ONE),
            new TickBand(new BigDecimal("5000"), new BigDecimal("2"))
    );
    private static final BigDecimal HK_MAX_TICK = new BigDecimal("5");

    /**
     * HKEX 11-band tick table; A-share uses a flat 0.01 CNY tick.
     */
    public static BigDecimal tickSize(String market, BigDecimal price) {
        if (MarketValidator.A_SHARE.equals(market)) {
            return new BigDecimal("0.01");
        }
        if (!MarketValidator.HK_STOCK.equals(market)) {
            throw new IllegalArgumentException("unsupported market: " + market);
        }
        BigDecimal reference = price == null || price.signum() <= 0 ? BigDecimal.ONE : price;
        for (TickBand band : HK_TICK_BANDS) {
            if (reference.compareTo(band.upperExclusive()) < 0) {
                return band.tick();
            }
        }
        return HK_MAX_TICK;
    }

    private BigDecimal roundToTick(BigDecimal value, String market, RoundingMode mode) {
        BigDecimal tick = tickSize(market, value);
        return value.divide(tick, 0, mode).multiply(tick).setScale(tick.scale(), RoundingMode.HALF_UP);
    }
}
