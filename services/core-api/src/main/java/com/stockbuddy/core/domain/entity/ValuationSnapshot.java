package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * One trading day of valuation multiples. Used only for historical percentiles —
 * never as a live quote.
 */
@Data
@TableName("valuation_snapshots")
public class ValuationSnapshot {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String market;

    private String secid;

    private LocalDate tradeDate;

    private BigDecimal peTtm;

    private BigDecimal pb;

    private BigDecimal dividendYield;

    private String source;

    private LocalDateTime createdAt;
}
