package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * User-level alert preferences. A missing row means all defaults: price alerts on,
 * near-trigger alerts on at 1%, nothing muted.
 */
@Data
@TableName("user_alert_settings")
public class UserAlertSettings {

    @TableId
    private Long userId;

    private Integer priceEnabled;

    private Integer nearTriggerEnabled;

    private BigDecimal nearTriggerPct;

    private String mutedStockIds;

    private LocalDateTime updatedAt;
}
