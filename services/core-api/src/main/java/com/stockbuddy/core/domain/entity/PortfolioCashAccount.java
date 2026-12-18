package com.stockbuddy.core.domain.entity;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Per-currency cash account (design doc §7.8). The primary key is
 * {@code (user_id, currency)}, so it is read through explicit mapper SQL instead of a
 * single-column MyBatis-Plus id.
 */
@Data
public class PortfolioCashAccount {

    private Long userId;

    private String currency;

    private BigDecimal availableCash;

    private LocalDateTime updatedAt;
}
