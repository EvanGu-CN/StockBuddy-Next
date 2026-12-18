package com.stockbuddy.core.controller.dto;

import jakarta.validation.constraints.NotNull;

public record RestoreRequest(@NotNull Long historyId) {
}
