package com.stockbuddy.core.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record RegisterRequest(
        @NotBlank @Size(min = 3, max = 32)
        @Pattern(regexp = "^[A-Za-z0-9_]+$", message = "用户名仅允许字母、数字与下划线")
        String username,
        @NotBlank @Size(min = 6, max = 64) String password) {
}
