package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * Association between a report and another domain object (valuation, watchlist stock,
 * theme). Composite primary key handled by explicit SQL.
 */
@Data
@TableName("research_report_links")
public class ResearchReportLink {

    private Long reportId;

    private String targetType;

    private String targetId;
}
