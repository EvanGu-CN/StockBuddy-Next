package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Grounded research report produced by the bounded AI research agent, evolved into the
 * research library's main table (J-01).
 *
 * <p>Run-specific columns ({@code batchId}, {@code methodType}, {@code questionText}) are
 * nullable since V13: an imported report has no run at all. {@code reportMarkdown} /
 * {@code sanitizedHtml} stay the <em>current</em> version; immutable history lives in
 * {@code research_report_revisions}.
 */
@Data
@TableName("research_reports")
public class ResearchReport {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String batchId;

    private String methodType;

    private String market;

    private String secid;

    private String questionText;

    private Integer toolStepsUsed;

    private String citationsJson;

    /** 多 Agent 协作 trace（V21）：只读展示，不参与扣费/退款/档位判定。 */
    private String agentTraceJson;

    private BigDecimal groundingScore;

    private Integer numericMismatch;

    private String reportMarkdown;

    private String sanitizedHtml;

    /** VALUATION / DEEP_RESEARCH / DISCOVERY / NEWS_DIGEST / ASK_DYP / IMPORT */
    private String sourceType;

    private String title;

    private String summary;

    private Long currentRevisionId;

    /** ACTIVE / ARCHIVED */
    private String status;

    @TableLogic
    private Integer deleted;

    private LocalDateTime createdAt;
}
