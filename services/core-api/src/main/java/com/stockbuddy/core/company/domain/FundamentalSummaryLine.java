package com.stockbuddy.core.company.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One line of the four-line fundamental summary (营业收入 / 归母净利润 / ROE / EPS).
 *
 * <p>{@code value} and {@code yoy} are decimal strings; a missing metric keeps both
 * {@code null} so the UI renders {@code —} instead of a fabricated number.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record FundamentalSummaryLine(String key,
                                     String label,
                                     String value,
                                     String unit,
                                     String yoy) {
}
