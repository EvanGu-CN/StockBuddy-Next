package com.stockbuddy.core.controller.dto;

public record AuthUserView(Long id, String username, String role, Integer vipLevel) {
}
