package com.stockbuddy.core.controller.dto;

import com.stockbuddy.core.domain.entity.ResearchReport;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public record ResearchReportView(
        Long id,
        String methodType,
        String market,
        String secid,
        String questionText,
        Integer toolStepsUsed,
        BigDecimal groundingScore,
        Integer numericMismatch,
        String citationsJson,
        String agentTraceJson,
        String reportMarkdown,
        String sanitizedHtml,
        LocalDateTime createdAt
) {

    public static ResearchReportView from(ResearchReport report) {
        return new ResearchReportView(report.getId(), report.getMethodType(), report.getMarket(),
                report.getSecid(), report.getQuestionText(), report.getToolStepsUsed(),
                report.getGroundingScore(), report.getNumericMismatch(), report.getCitationsJson(),
                report.getAgentTraceJson(), report.getReportMarkdown(), report.getSanitizedHtml(),
                report.getCreatedAt());
    }
}
