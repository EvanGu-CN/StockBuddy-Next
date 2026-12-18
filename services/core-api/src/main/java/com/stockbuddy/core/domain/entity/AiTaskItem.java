package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("ai_task_items")
public class AiTaskItem {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String subTaskId;

    private String batchId;

    private Long userId;

    private Long watchlistStockId;

    private String stockName;

    private String market;

    private String secid;

    private String status;

    private String valuationMode;

    private String singleflightRole;

    private Integer cacheHit;

    private Integer degraded;

    private String modelUsed;

    private Integer repairAttempts;

    private Integer promptTokens;

    private Integer completionTokens;

    private Integer latencyMs;

    private String errorCode;

    private String errorMessage;

    /** Evidence pipeline attribution (per-provider hits/errors/latency) for refusals. */
    private String evidenceReportJson;

    private Long resultId;

    private Integer unitPoints;

    private Integer refunded;

    private LocalDateTime dispatchedAt;

    private LocalDateTime finishedAt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
