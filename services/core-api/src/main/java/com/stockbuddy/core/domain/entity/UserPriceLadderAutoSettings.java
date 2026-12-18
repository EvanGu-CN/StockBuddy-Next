package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Whether a completed valuation may pre-fill a read-only reference ladder, and in which mode.
 */
@Data
@TableName("user_price_ladder_auto_settings")
public class UserPriceLadderAutoSettings {

    @TableId(value = "user_id", type = IdType.INPUT)
    private Long userId;

    private Integer enabled;

    private String mode;

    private BigDecimal stepPct;

    private LocalDateTime updatedAt;
}
