package com.stockbuddy.core.company.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.company.domain.AhPremiumView;
import com.stockbuddy.core.company.domain.BlockStatus;
import com.stockbuddy.core.company.domain.FxRate;
import com.stockbuddy.core.domain.entity.AhPair;
import com.stockbuddy.core.domain.mapper.AhPairMapper;
import com.stockbuddy.core.quote.domain.QuoteBatch;
import com.stockbuddy.core.quote.domain.QuoteSnapshot;
import com.stockbuddy.core.quote.domain.QuoteTarget;
import com.stockbuddy.core.quote.service.QuoteService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * A/H premium (design doc §7.9).
 *
 * <pre>
 * premiumPct  = (A价 / (H价 × HKD/CNY) - 1) × 100
 * discountPct = (1 - H价 × HKD/CNY / A价) × 100
 * </pre>
 *
 * <p>Read-only comparison: the two listings keep their own currency, market and secid, and
 * nothing is merged or written. The after-tax dividend yield applies a 20% tax
 * approximation and is displayed only.
 */
@Service
public class AhPremiumService {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal ONE = BigDecimal.ONE;
    private static final BigDecimal AFTER_TAX_FACTOR = new BigDecimal("0.80");

    private final AhPairMapper pairMapper;
    private final QuoteService quoteService;
    private final FxService fxService;

    public AhPremiumService(AhPairMapper pairMapper, QuoteService quoteService, FxService fxService) {
        this.pairMapper = pairMapper;
        this.quoteService = quoteService;
        this.fxService = fxService;
    }

    public AhPremiumView premium(String market, String secid) {
        MarketValidator.validate(market, secid);
        AhPair pair = findPair(market, secid);
        if (pair == null) {
            return AhPremiumView.missing(market, secid, null, "未收录该标的的 A/H 对照，暂不计算溢价");
        }

        QuoteBatch batch = quoteService.quotes(List.of(
                QuoteTarget.of(pair.getAMarket(), pair.getASecid()),
                QuoteTarget.of(pair.getHMarket(), pair.getHSecid())));
        if (batch.items().size() < 2) {
            return AhPremiumView.missing(market, secid, pair.getCompanyName(), "A/H 行情未同时返回");
        }
        QuoteSnapshot a = batch.items().get(0);
        QuoteSnapshot h = batch.items().get(1);

        BigDecimal aPrice = decimal(a.last());
        BigDecimal hPrice = decimal(h.last());
        FxRate fx = fxService.hkdCny();

        if (fx == null) {
            return new AhPremiumView(market, secid, pair.getCompanyName(),
                    pair.getAMarket(), pair.getASecid(), pair.getHMarket(), pair.getHSecid(),
                    a.last(), h.last(), null, null, false,
                    null, null, latestAsOf(a, h),
                    h.dividendYield(), afterTax(h.dividendYield()), AhPremiumView.DIVIDEND_YIELD_NOTE,
                    BlockStatus.DOWN, "汇率暂不可用，未计算溢价");
        }
        if (aPrice == null || hPrice == null) {
            return new AhPremiumView(market, secid, pair.getCompanyName(),
                    pair.getAMarket(), pair.getASecid(), pair.getHMarket(), pair.getHSecid(),
                    a.last(), h.last(), fx.rate().toPlainString(), fx.asOf(), fx.stale(),
                    null, null, latestAsOf(a, h), h.dividendYield(), afterTax(h.dividendYield()),
                    AhPremiumView.DIVIDEND_YIELD_NOTE, BlockStatus.MISSING,
                    "缺少 A 股或 H 股现价，未计算溢价");
        }

        BigDecimal hInCny = hPrice.multiply(fx.rate());
        BigDecimal premium = aPrice.divide(hInCny, 6, RoundingMode.HALF_UP)
                .subtract(ONE).multiply(HUNDRED).setScale(2, RoundingMode.HALF_UP);
        BigDecimal discount = ONE.subtract(hInCny.divide(aPrice, 6, RoundingMode.HALF_UP))
                .multiply(HUNDRED).setScale(2, RoundingMode.HALF_UP);

        return new AhPremiumView(market, secid, pair.getCompanyName(),
                pair.getAMarket(), pair.getASecid(), pair.getHMarket(), pair.getHSecid(),
                aPrice.toPlainString(), hPrice.toPlainString(),
                fx.rate().toPlainString(), fx.asOf(), fx.stale(),
                premium.toPlainString(), discount.toPlainString(),
                latestAsOf(a, h),
                h.dividendYield(), afterTax(h.dividendYield()), AhPremiumView.DIVIDEND_YIELD_NOTE,
                BlockStatus.OK, null);
    }

    private AhPair findPair(String market, String secid) {
        List<AhPair> rows = pairMapper.selectList(new LambdaQueryWrapper<AhPair>()
                .and(wrapper -> wrapper
                        .and(a -> a.eq(AhPair::getAMarket, market).eq(AhPair::getASecid, secid))
                        .or(h -> h.eq(AhPair::getHMarket, market).eq(AhPair::getHSecid, secid)))
                .orderByDesc(AhPair::getVerified)
                .orderByAsc(AhPair::getId)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private String afterTax(String dividendYield) {
        BigDecimal gross = decimal(dividendYield);
        if (gross == null) {
            return null;
        }
        return gross.multiply(AFTER_TAX_FACTOR).setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private String latestAsOf(QuoteSnapshot a, QuoteSnapshot h) {
        String left = a.asOf();
        String right = h.asOf();
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return left.compareTo(right) >= 0 ? left : right;
    }

    private BigDecimal decimal(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
