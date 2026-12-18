package com.stockbuddy.core.controller.dto;

import com.stockbuddy.core.domain.entity.AiEvalRun;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * One offline eval run.
 *
 * <p>The first metrics existed before O-03 and keep their exact column semantics. The
 * refusal / contract / valuation-coverage metrics are written by the Python harness into
 * V18 columns, so the history table can compare runs without parsing {@code summary_json};
 * runs created before V18 simply expose {@code null}.
 */
public record EvalRunView(
        Long id,
        String engineVersion,
        String mode,
        String strategy,
        int caseCount,
        Double successRate,
        Double avgGroundingScore,
        Double refusalAccuracy,
        Double contractPassRate,
        Double valuationCitationCoverage,
        Double falseRefusalRate,
        Integer refusedCases,
        Integer expectedRefusalCases,
        Integer avgTotalTokens,
        Integer avgLatencyMs,
        String status,
        LocalDateTime createdAt
) {

    public static EvalRunView from(AiEvalRun run) {
        int total = run.getTotalCases() == null ? 0 : run.getTotalCases();
        int ok = run.getOkCases() == null ? 0 : run.getOkCases();
        // O-03 起使用显式 success_rate（只统计应成功用例）；旧运行回退到 ok/total。
        Double successRate = doubleOf(run.getSuccessRate());
        if (successRate == null) {
            successRate = total == 0 ? null : Math.round((ok * 10000.0) / total) / 100.0;
        }
        return new EvalRunView(
                run.getId(), run.getEngineVersion(), run.getMode(), run.getStrategy(),
                total, successRate, doubleOf(run.getCitationCoverage()),
                doubleOf(run.getRefusalAccuracy()),
                doubleOf(run.getContractPassRate()),
                doubleOf(run.getValuationCitationCoverage()),
                doubleOf(run.getFalseRefusalRate()),
                run.getRefusedCases(),
                run.getExpectedRefusalCases(),
                run.getAvgTotalTokens(),
                run.getAvgLatencyMs(),
                run.getStatus(), run.getStartedAt());
    }

    private static Double doubleOf(BigDecimal value) {
        return value == null ? null : value.doubleValue();
    }
}
