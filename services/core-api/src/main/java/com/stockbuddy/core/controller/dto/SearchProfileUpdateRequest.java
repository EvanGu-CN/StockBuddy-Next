package com.stockbuddy.core.controller.dto;

import jakarta.validation.constraints.NotBlank;

public record SearchProfileUpdateRequest(
        @NotBlank String providerName,
        @NotBlank String providerType,
        String apiBase,
        String searchTopic,
        String apiKey
) {
}
