package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * One report period of a company's key financial metrics.
 *
 * <p>Identity is {@code (market, secid, reportDate, reportType)}; a metric the upstream does
 * not provide stays {@code null} — never {@code 0} and never carried over from another period.
 */
@Data
@TableName("fundamental_snapshots")
public class FundamentalSnapshot {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String market;

    private String secid;

    private LocalDate reportDate;

    private String reportType;

    private String currency;

    private BigDecimal revenue;

    private BigDecimal netProfit;

    private BigDecimal roe;

    private BigDecimal eps;

    private BigDecimal bvps;

    private BigDecimal revenueYoy;

    private BigDecimal profitYoy;

    private String source;

    private LocalDateTime fetchedAt;

    private LocalDateTime createdAt;
}
