package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("ai_point_ledger")
public class AiPointLedger {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private Integer changePoints;

    private Integer balanceAfter;

    private String action;

    private String refId;

    private String idempotencyKey;

    private String detail;

    private String feature;

    private String stockName;

    private String market;

    private String secid;

    private Long conversationId;

    private String taskId;

    private String contextTitle;

    private LocalDateTime createdAt;
}
