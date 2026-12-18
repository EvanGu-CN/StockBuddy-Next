package com.stockbuddy.core.platform.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Public view of one {@code ai_jobs} row plus its step log. {@code inputJson} is intentionally
 * not echoed: it can contain the holdings snapshot, and the report already carries what the
 * UI needs.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record JobView(
        String jobId,
        String jobType,
        String status,
        String aiSource,
        String traceId,
        int pointsCharged,
        int progressCurrent,
        int progressTotal,
        String progressText,
        String resultType,
        String resultId,
        String errorCode,
        String errorMessage,
        LocalDateTime createdAt,
        LocalDateTime startedAt,
        LocalDateTime finishedAt,
        boolean refunded,
        List<JobStepView> steps) {

    public JobView {
        steps = steps == null ? List.of() : List.copyOf(steps);
    }
}
