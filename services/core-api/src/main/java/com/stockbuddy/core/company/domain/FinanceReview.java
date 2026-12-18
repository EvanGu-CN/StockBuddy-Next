package com.stockbuddy.core.company.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * "财报待复核" verdict (design doc §7.2).
 *
 * <ul>
 *   <li>{@code needed} — the newest report period is later than the last ladder change and the
 *       stock still has effective buy/sell tiers, so the plan deserves a second look;</li>
 *   <li>{@code valOlder} — the newest valuation predates the report, so its weighted value
 *       does not reflect the latest financials.</li>
 * </ul>
 *
 * <p>Both flags are advisory only: nothing is ever rewritten automatically.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record FinanceReview(boolean needed,
                            String reportDate,
                            String ladderDate,
                            boolean valOlder,
                            String reason) {

    public static FinanceReview notApplicable(String reason) {
        return new FinanceReview(false, null, null, false, reason);
    }
}
