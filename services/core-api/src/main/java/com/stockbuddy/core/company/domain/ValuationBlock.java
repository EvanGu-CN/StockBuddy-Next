package com.stockbuddy.core.company.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.stockbuddy.core.quote.domain.LadderLevel;

import java.util.List;

/**
 * 估值块: the AI scenario band, the weighted present value, the read-only reference ladder
 * and where the current price sits relative to it.
 *
 * <p>{@code pricePosition}: {@code above_sell1} / {@code in_buy_zone} / {@code waiting}.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ValuationBlock(String status,
                             String reason,
                             String weightedValue,
                             String low,
                             String mid,
                             String high,
                             String dataAsOf,
                             String currency,
                             String currentPrice,
                             String pricePosition,
                             List<LadderLevel> referenceBuy,
                             List<LadderLevel> referenceSell,
                             String tickRule) {

    public ValuationBlock {
        referenceBuy = referenceBuy == null ? List.of() : List.copyOf(referenceBuy);
        referenceSell = referenceSell == null ? List.of() : List.copyOf(referenceSell);
    }

    public static ValuationBlock missing(String reason) {
        return new ValuationBlock(BlockStatus.MISSING, reason, null, null, null, null, null, null,
                null, null, List.of(), List.of(), null);
    }

    public static ValuationBlock invalid(String reason) {
        return new ValuationBlock(BlockStatus.INVALID, reason, null, null, null, null, null, null,
                null, null, List.of(), List.of(), null);
    }
}
