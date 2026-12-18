package com.stockbuddy.core.controller.dto;

import jakarta.validation.constraints.NotBlank;

public record AiProfileActivateRequest(
        @NotBlank String providerName
) {
}
