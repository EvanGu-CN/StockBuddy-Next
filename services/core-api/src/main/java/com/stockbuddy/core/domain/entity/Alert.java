package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * One row in the unified alert inbox (I-01). {@code event_key} is the domain-level
 * idempotency key, additionally protected by {@code uk_alert_user_event}.
 */
@Data
@TableName("alerts")
public class Alert {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private Long stockId;

    private String stockName;

    private String market;

    private String secid;

    private String category;

    private String severity;

    private String eventKey;

    private String title;

    private String summary;

    private String targetUrl;

    private BigDecimal triggerValue;

    private BigDecimal currentValue;

    private Boolean isDemo;

    private LocalDateTime readAt;

    private LocalDateTime createdAt;
}
