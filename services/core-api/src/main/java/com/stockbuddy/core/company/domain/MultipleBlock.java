package com.stockbuddy.core.company.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * PE or PB block: current multiple, its historical percentile, the window's median
 * multiple, and the price that median implies at today's per-share metric.
 *
 * <p>{@code impliedPrice = multiple × basis} is only emitted when the quote and the
 * newest report are within {@code priceReference.maxGapDays}; otherwise the block is
 * {@code invalid} with the gap spelled out in {@code reason}.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record MultipleBlock(String status,
                            String reason,
                            String current,
                            String percentile,
                            String multiple,
                            String impliedPrice,
                            String currency,
                            String windowYears,
                            Integer sampleSize,
                            String basis) {

    public static MultipleBlock missing(String reason) {
        return new MultipleBlock(BlockStatus.MISSING, reason, null, null, null, null, null,
                null, null, null);
    }

    public static MultipleBlock invalid(String reason, String current) {
        return new MultipleBlock(BlockStatus.INVALID, reason, current, null, null, null, null,
                null, null, null);
    }
}
