package com.stockbuddy.core.controller.dto;

import java.time.LocalDateTime;

public record PointLedgerView(Long id, Integer changePoints, Integer balanceAfter, String action,
                              String refId, String detail, LocalDateTime createdAt,
                              String feature, String stockName, String market, String secid,
                              Long conversationId, String taskId, String contextTitle) {
}
