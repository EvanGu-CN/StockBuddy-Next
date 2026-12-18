package com.stockbuddy.core.controller.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDateTime;

public record PriceHistoryView(Long id, String changeSource, LocalDateTime createdAt, JsonNode snapshot) {
}
