package com.stockbuddy.core.alert.domain;

import java.math.BigDecimal;
import java.util.List;

/**
 * All fields optional: omitted values keep their current setting. Validation is applied in
 * {@code AlertService} (percentage range, muted list size).
 */
public record AlertSettingsRequest(
        Boolean priceEnabled,
        Boolean nearTriggerEnabled,
        BigDecimal nearTriggerPct,
        List<Long> mutedStockIds
) {
}
