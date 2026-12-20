package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName("ai_eval_cases")
public class AiEvalCase {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String runUid;

    private String market;

    private String secid;

    private String stockName;

    private String category;

    private String structureStatus;

    private Integer latencyMs;

    private Integer promptTokens;

    private Integer completionTokens;

    private Integer repairAttempts;

    private Integer degraded;

    private BigDecimal weightedValue;

    private Integer citationCount;

    private BigDecimal score;

    private LocalDateTime createdAt;
}
