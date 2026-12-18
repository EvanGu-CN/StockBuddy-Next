package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Offline eval run header written by the Python eval harness (rag/ai_eval_* ownership).
 */
@Data
@TableName("ai_eval_runs")
public class AiEvalRun {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String runUid;

    private String mode;

    private String strategy;

    private String datasetName;

    private String engineVersion;

    private String status;

    private Integer totalCases;

    private Integer okCases;

    private Integer degradedCases;

    private Integer failedCases;

    private Integer avgLatencyMs;

    private Integer avgPromptTokens;

    private Integer avgCompletionTokens;

    private BigDecimal citationCoverage;

    /** O-03: refusal / contract / valuation-coverage metrics (V18 / V19). */
    private BigDecimal successRate;

    private Integer refusedCases;

    private Integer expectedRefusalCases;

    private BigDecimal refusalAccuracy;

    private BigDecimal falseRefusalRate;

    private BigDecimal contractPassRate;

    private BigDecimal valuationCitationCoverage;

    private Integer avgTotalTokens;

    private String summaryJson;

    private LocalDateTime startedAt;

    private LocalDateTime finishedAt;
}
