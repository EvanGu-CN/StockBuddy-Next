package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Position snapshot rebuilt from {@code holding_transactions} (design doc §7.8).
 * The row is unique per {@code (user_id, market, secid)} so an A-share and its H-share
 * listing are always two independent positions.
 */
@Data
@TableName("holdings")
public class Holding {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private Long stockId;

    private String stockName;

    private String market;

    private String secid;

    private String currency;

    private BigDecimal quantity;

    private BigDecimal averageCost;

    private BigDecimal targetWeightPct;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
