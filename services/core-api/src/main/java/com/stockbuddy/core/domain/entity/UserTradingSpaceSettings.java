package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * User override of the buy/sell trading-space thresholds (default 20 / 30 / 50).
 */
@Data
@TableName("user_trading_space_settings")
public class UserTradingSpaceSettings {

    @TableId(value = "user_id", type = IdType.INPUT)
    private Long userId;

    // the digits are part of the column name, so camel-case mapping cannot infer it
    @TableField("threshold_1")
    private BigDecimal threshold1;

    @TableField("threshold_2")
    private BigDecimal threshold2;

    @TableField("threshold_3")
    private BigDecimal threshold3;

    private LocalDateTime updatedAt;
}
