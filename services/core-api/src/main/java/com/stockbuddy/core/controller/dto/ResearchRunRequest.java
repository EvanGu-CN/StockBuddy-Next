package com.stockbuddy.core.controller.dto;

import jakarta.validation.constraints.NotBlank;

public record ResearchRunRequest(
        @NotBlank String methodType,
        @NotBlank String market,
        @NotBlank String secid,
        @NotBlank String stockName,
        String question,
        String aiSource
) {
}
