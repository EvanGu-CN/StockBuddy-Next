package com.stockbuddy.core.alert.domain;

import com.stockbuddy.core.domain.entity.Alert;

import java.time.LocalDateTime;

/**
 * Alert inbox row. Prices are plain decimal strings so the browser never does float math.
 */
public record AlertView(
        Long id,
        Long stockId,
        String stockName,
        String market,
        String secid,
        String category,
        String severity,
        String title,
        String summary,
        String targetUrl,
        String triggerValue,
        String currentValue,
        LocalDateTime readAt,
        LocalDateTime createdAt
) {

    public static AlertView from(Alert alert) {
        return new AlertView(alert.getId(), alert.getStockId(), alert.getStockName(),
                alert.getMarket(), alert.getSecid(), alert.getCategory(), alert.getSeverity(),
                alert.getTitle(), alert.getSummary(), alert.getTargetUrl(),
                plain(alert.getTriggerValue()), plain(alert.getCurrentValue()),
                alert.getReadAt(), alert.getCreatedAt());
    }

    private static String plain(java.math.BigDecimal value) {
        return value == null ? null : value.toPlainString();
    }
}
