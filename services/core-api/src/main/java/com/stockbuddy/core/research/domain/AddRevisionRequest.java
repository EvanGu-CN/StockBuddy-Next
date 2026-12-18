package com.stockbuddy.core.research.domain;

import jakarta.validation.constraints.NotBlank;

public record AddRevisionRequest(
        @NotBlank String contentMd,
        String citationsJson,
        String modelName
) {
}
