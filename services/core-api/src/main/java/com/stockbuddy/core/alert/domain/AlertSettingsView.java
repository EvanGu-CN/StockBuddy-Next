package com.stockbuddy.core.alert.domain;

import java.util.List;

public record AlertSettingsView(
        boolean priceEnabled,
        boolean nearTriggerEnabled,
        String nearTriggerPct,
        List<Long> mutedStockIds
) {
}
