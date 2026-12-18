package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Step log of one {@link AiJob}; {@code (job_id, step_no)} is unique so a replayed Kafka
 * event can only upsert, never duplicate a step.
 */
@Data
@TableName("ai_job_steps")
public class AiJobStep {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String jobId;

    private Integer stepNo;

    private String stepKey;

    private String status;

    private String outputJson;

    private LocalDateTime startedAt;

    private LocalDateTime finishedAt;
}
