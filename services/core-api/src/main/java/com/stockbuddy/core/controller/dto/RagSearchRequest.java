package com.stockbuddy.core.controller.dto;

import jakarta.validation.constraints.NotBlank;

public record RagSearchRequest(
        @NotBlank String query,
        @NotBlank String market,
        @NotBlank String secid,
        Integer topK
) {
}
