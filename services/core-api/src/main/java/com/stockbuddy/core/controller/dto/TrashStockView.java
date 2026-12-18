package com.stockbuddy.core.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDateTime;

/**
 * One row of the watchlist recycle bin (F-02). Only the identity of the trashed watchlist
 * entry plus its deletion time is exposed — the price ladder belongs to the active row.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record TrashStockView(
        Long id,
        String name,
        String market,
        String secid,
        String currency,
        int buyLevelsCount,
        int sellLevelsCount,
        LocalDateTime deletedAt,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
}
