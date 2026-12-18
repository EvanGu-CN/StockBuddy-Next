package com.stockbuddy.core.controller.dto;

import java.time.LocalDateTime;
import java.util.List;

public record BatchView(String batchId, String batchType, String status, String aiSource, String traceId,
                        int totalCount, int successCount, int failedCount, int pointsCharged,
                        LocalDateTime createdAt, LocalDateTime finishedAt, List<TaskItemView> items) {
}
