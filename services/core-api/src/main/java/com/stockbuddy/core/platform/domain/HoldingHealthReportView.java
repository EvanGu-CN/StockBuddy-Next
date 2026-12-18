package com.stockbuddy.core.platform.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDateTime;

/**
 * Sanitised holding-health report. Only the caller's own reports are ever returned.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record HoldingHealthReportView(
        Long id,
        String jobId,
        String promptVersion,
        String modelName,
        String reportMarkdown,
        String sanitizedHtml,
        LocalDateTime createdAt) {
}
