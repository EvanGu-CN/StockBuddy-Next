package com.stockbuddy.core.portfolio.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record TransactionView(
        Long id,
        Long holdingId,
        String stockName,
        String market,
        String secid,
        String currency,
        String txType,
        LocalDate tradeDate,
        BigDecimal quantity,
        BigDecimal price,
        BigDecimal fee,
        BigDecimal cashAmount,
        BigDecimal realizedPnl,
        String note,
        LocalDateTime createdAt) {
}
