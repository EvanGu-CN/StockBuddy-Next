package com.stockbuddy.core.controller.dto;

import jakarta.validation.constraints.NotBlank;

public record SearchProfileRequest(
        @NotBlank String providerName,
        @NotBlank String providerType,
        String apiBase,
        String searchTopic,
        @NotBlank String apiKey
) {
}
