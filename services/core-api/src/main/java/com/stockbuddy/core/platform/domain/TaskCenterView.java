package com.stockbuddy.core.platform.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDateTime;

/**
 * Unified task-center row. {@code kind} distinguishes the fan-out batch model from the
 * single-instance job model without merging their tables (design doc §4.4).
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record TaskCenterView(
        String id,
        String kind,
        String type,
        String status,
        int progressCurrent,
        int progressTotal,
        String progressText,
        int pointsCharged,
        LocalDateTime createdAt,
        LocalDateTime finishedAt,
        String title,
        String targetSummary,
        int successCount,
        int failedCount,
        int refundedPoints,
        int netPointsCharged,
        String aiSource,
        String resultType,
        String resultId,
        Long conversationId) {

    public TaskCenterView(
            String id, String kind, String type, String status,
            int progressCurrent, int progressTotal, String progressText,
            int pointsCharged, LocalDateTime createdAt, LocalDateTime finishedAt) {
        this(id, kind, type, status, progressCurrent, progressTotal, progressText,
                pointsCharged, createdAt, finishedAt,
                null, null, 0, 0, 0, pointsCharged, null, null, null, null);
    }
}
