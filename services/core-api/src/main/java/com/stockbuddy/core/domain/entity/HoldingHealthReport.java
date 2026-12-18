package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Sanitised holding-health report produced by an {@code ai_jobs(HOLDING_HEALTH)} run
 * (design doc §5.2 V6 / H-05).
 */
@Data
@TableName("holding_health_reports")
public class HoldingHealthReport {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String jobId;

    private String promptVersion;

    private String modelName;

    private String snapshotJson;

    private String reportMarkdown;

    private String sanitizedHtml;

    private LocalDateTime createdAt;
}
