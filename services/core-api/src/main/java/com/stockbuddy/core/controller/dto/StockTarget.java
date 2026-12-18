package com.stockbuddy.core.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record StockTarget(
        @NotBlank String market,
        @NotBlank @Size(max = 20) String secid,
        @NotBlank @Size(max = 80) String stockName,
        Long watchlistStockId) {
}
