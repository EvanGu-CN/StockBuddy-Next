package com.stockbuddy.core.company.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A/H premium view (design doc §7.9).
 *
 * <pre>
 * premiumPct  = (A价 / (H价 × HKD/CNY) - 1) × 100   // 正数表示 A 股溢价
 * discountPct = (1 - H价 × HKD/CNY / A价) × 100    // 正数表示 H 股折价
 * </pre>
 *
 * <p>The two listings stay separate entities — nothing is merged, only compared.
 * The after-tax dividend yield applies a 20% dividend-tax approximation and is shown
 * for reference only; it never feeds a valuation.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AhPremiumView(String market,
                            String secid,
                            String companyName,
                            String aMarket,
                            String aSecid,
                            String hMarket,
                            String hSecid,
                            String aPrice,
                            String hPrice,
                            String fxRate,
                            String fxAsOf,
                            boolean fxStale,
                            String premiumPct,
                            String discountPct,
                            String quoteAsOf,
                            String dividendYield,
                            String dividendYieldAfterTax,
                            String dividendYieldNote,
                            String status,
                            String reason) {

    public static final String DIVIDEND_YIELD_NOTE = "港股通税后股息率按 20% 股息税近似，仅展示，不参与估值";

    public static AhPremiumView missing(String market, String secid, String companyName, String reason) {
        return new AhPremiumView(market, secid, companyName, null, null, null, null,
                null, null, null, null, false, null, null, null, null, null, null,
                BlockStatus.MISSING, reason);
    }
}
