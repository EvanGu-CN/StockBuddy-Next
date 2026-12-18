package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * Single source of truth of the position ledger (design doc §7.8). Every quantity, cost and
 * cash change is replayed from these rows in {@code (trade_date, id)} order.
 */
@Data
@TableName("holding_transactions")
public class HoldingTransaction {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private Long holdingId;

    private String stockName;

    private String market;

    private String secid;

    private String currency;

    private String txType;

    private LocalDate tradeDate;

    private BigDecimal quantity;

    private BigDecimal price;

    private BigDecimal fee;

    private BigDecimal cashAmount;

    private BigDecimal realizedPnl;

    private String note;

    private LocalDateTime createdAt;
}
