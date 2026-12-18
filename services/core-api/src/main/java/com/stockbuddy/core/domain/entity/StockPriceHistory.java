package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("stock_price_history")
public class StockPriceHistory {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long stockId;

    private Long userId;

    private String changeSource;

    private String snapshotJson;

    private LocalDateTime createdAt;
}
