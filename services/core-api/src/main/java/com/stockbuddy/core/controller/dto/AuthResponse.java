package com.stockbuddy.core.controller.dto;

public record AuthResponse(String token, AuthUserView user) {
}
