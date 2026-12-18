package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Enabled buy/sell level counts for one user (design doc §5.2 V5). Stored separately from
 * the stock row: the count is a user preference, the prices are per instrument.
 */
@Data
@TableName("user_price_level_settings")
public class UserPriceLevelSettings {

    @TableId(value = "user_id", type = IdType.INPUT)
    private Long userId;

    private Integer buyLevels;

    private Integer sellLevels;

    private LocalDateTime updatedAt;
}
