package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Single-instance AI job (design doc §4.4 / §5.2 V12). Fan-out valuation work stays in
 * {@code ai_batches + ai_task_items}; long single-instance work (health check, discovery,
 * deep research, digest) lives here.
 */
@Data
@TableName("ai_jobs")
public class AiJob {

    @TableId(value = "job_id", type = IdType.INPUT)
    private String jobId;

    private Long userId;

    private String jobType;

    private String status;

    private String aiSource;

    private Integer pointsCharged;

    private Integer progressCurrent;

    private Integer progressTotal;

    private String progressText;

    private String inputJson;

    private String resultType;

    private String resultId;

    private String idempotencyKey;

    private String traceId;

    private String errorCode;

    private String errorMessage;

    private LocalDateTime heartbeatAt;

    private LocalDateTime startedAt;

    private LocalDateTime finishedAt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
