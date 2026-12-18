package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("ai_batches")
public class AiBatch {

    @TableId(value = "batch_id", type = IdType.INPUT)
    private String batchId;

    private Long userId;

    private String batchType;

    private String status;

    private String aiSource;

    private String valuationMode;

    /** O-04: trace id created with the batch and echoed by every Kafka event. */
    private String traceId;

    private Integer totalCount;

    private Integer successCount;

    private Integer failedCount;

    private Integer pointsCharged;

    private LocalDateTime createdAt;

    private LocalDateTime finishedAt;
}
