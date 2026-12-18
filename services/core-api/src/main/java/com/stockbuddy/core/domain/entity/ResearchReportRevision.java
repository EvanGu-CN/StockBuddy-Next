package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Immutable version of a research report. Rows are only ever inserted: {@code revision_no}
 * is unique per report and an existing revision is never rewritten.
 */
@Data
@TableName("research_report_revisions")
public class ResearchReportRevision {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long reportId;

    private Integer revisionNo;

    private String contentMd;

    private String contentHash;

    private String citationsJson;

    private String engineVersion;

    private String modelName;

    private LocalDateTime createdAt;
}
