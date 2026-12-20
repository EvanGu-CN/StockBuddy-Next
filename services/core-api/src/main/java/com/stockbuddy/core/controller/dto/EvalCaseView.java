package com.stockbuddy.core.controller.dto;

import com.stockbuddy.core.domain.entity.AiEvalCase;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public record EvalCaseView(
        Long id,
        String market,
        String secid,
        String stockName,
        String category,
        String structureStatus,
        Integer latencyMs,
        Integer promptTokens,
        Integer completionTokens,
        Integer repairAttempts,
        boolean degraded,
        BigDecimal weightedValue,
        Integer citationCount,
        Double citationCoverage,
        LocalDateTime createdAt
) {
    public static EvalCaseView from(AiEvalCase c) {
        return new EvalCaseView(
                c.getId(),
                c.getMarket(),
                c.getSecid(),
                c.getStockName(),
                c.getCategory(),
                c.getStructureStatus(),
                c.getLatencyMs(),
                c.getPromptTokens(),
                c.getCompletionTokens(),
                c.getRepairAttempts(),
                c.getDegraded() != null && c.getDegraded() == 1,
                c.getWeightedValue(),
                c.getCitationCount(),
                c.getScore() == null ? null : c.getScore().doubleValue(),
                c.getCreatedAt()
        );
    }
}
