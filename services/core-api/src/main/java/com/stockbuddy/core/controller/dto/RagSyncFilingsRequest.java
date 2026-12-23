package com.stockbuddy.core.controller.dto;

import jakarta.validation.constraints.NotBlank;

public record RagSyncFilingsRequest(
        @NotBlank(message = "market 不能为空") String market,
        @NotBlank(message = "secid 不能为空") String secid,
        @NotBlank(message = "stockName 不能为空") String stockName,
        Integer maxDocs
) {
}
