package com.stockbuddy.core.controller.dto;

import jakarta.validation.constraints.NotNull;

public record ApplyValuationRequest(@NotNull Long valuationId, @NotNull Long stockId) {
}
