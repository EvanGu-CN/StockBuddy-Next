package com.stockbuddy.core.quote.domain;

/**
 * One effective (enabled) price tier of the current user, rendered as a horizontal
 * line on the chart. Tiers beyond the enabled count stay dormant and are not emitted.
 */
public record LadderLevel(int tier, String price) {
}
