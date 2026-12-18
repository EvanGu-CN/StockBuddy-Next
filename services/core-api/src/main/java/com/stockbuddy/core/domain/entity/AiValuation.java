package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@TableName("ai_valuations")
public class AiValuation {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String batchId;

    private Long watchlistStockId;

    private String market;

    private String secid;

    private String stockName;

    private String currency;

    private String engineVersion;

    private LocalDate dataAsOf;

    private BigDecimal weightedValue;

    private String uncertainty;

    private String qualityFlags;

    private String scenariosJson;

    private String citationsJson;

    private String fullReportMd;

    private String sanitizedHtml;

    private String structureStatus;

    private String valuationMode;

    private LocalDateTime createdAt;
}
