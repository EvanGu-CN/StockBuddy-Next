package com.stockbuddy.core.controller.dto;

import jakarta.validation.constraints.NotBlank;

public record AiProfileRequest(
        @NotBlank String providerName,
        String apiBase,
        @NotBlank String modelName,
        @NotBlank String apiKey,
        Boolean thinkingEnabled,
        Boolean webSearchEnabled
) {
}
