package com.stockbuddy.core.settings.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;

/**
 * Effective trading-space thresholds plus a human-readable grade of the band itself and
 * whether they come from a user override.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record TradingSpaceSettingsView(
        BigDecimal threshold1,
        BigDecimal threshold2,
        BigDecimal threshold3,
        boolean custom,
        String hint) {
}
