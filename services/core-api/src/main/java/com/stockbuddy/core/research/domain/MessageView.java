package com.stockbuddy.core.research.domain;

import java.time.LocalDateTime;

public record MessageView(
        Long id,
        String role,
        String contentMd,
        String sanitizedHtml,
        String citationsJson,
        Integer promptTokens,
        Integer completionTokens,
        String modelName,
        LocalDateTime createdAt
) {
}
