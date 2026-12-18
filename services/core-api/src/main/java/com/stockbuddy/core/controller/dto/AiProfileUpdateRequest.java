package com.stockbuddy.core.controller.dto;

import jakarta.validation.constraints.NotBlank;

public record AiProfileUpdateRequest(
        @NotBlank String providerName,
        String apiBase,
        @NotBlank String modelName,
        String apiKey,
        Boolean thinkingEnabled,
        Boolean webSearchEnabled
) {
}
