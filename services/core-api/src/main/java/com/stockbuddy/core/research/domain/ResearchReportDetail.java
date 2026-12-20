package com.stockbuddy.core.research.domain;

import java.time.LocalDateTime;
import java.util.List;

public record ResearchReportDetail(
        Long id,
        String sourceType,
        String methodType,
        String title,
        String summary,
        String market,
        String secid,
        String status,
        Long currentRevisionId,
        Integer currentRevisionNo,
        String contentMd,
        String sanitizedHtml,
        String citationsJson,
        String agentTraceJson,
        List<RevisionView> revisions,
        LocalDateTime createdAt
) {
}
