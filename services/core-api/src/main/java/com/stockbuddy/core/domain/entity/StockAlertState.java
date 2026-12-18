package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * Per-(user, stock) alert scan state. The composite primary key is handled by explicit
 * SQL in {@code StockAlertStateMapper} instead of a MyBatis-Plus single-id key.
 *
 * <p>{@code buyTier}/{@code sellTier} are the deepest tiers already alerted during the
 * current visit of that side (visitTier); {@code buyNotifiedTier}/{@code sellNotifiedTier}
 * paired with their dates are the per-day cap.
 */
@Data
@TableName("stock_alert_states")
public class StockAlertState {

    private Long userId;

    private Long stockId;

    private Integer buyTier;

    private Integer sellTier;

    private Integer buyNotifiedTier;

    private Integer sellNotifiedTier;

    private LocalDate buyNotifiedDate;

    private LocalDate sellNotifiedDate;

    private LocalDate nearBuyNotifiedDate;

    private LocalDate nearSellNotifiedDate;

    private BigDecimal lastPrice;

    private LocalDateTime updatedAt;
}
