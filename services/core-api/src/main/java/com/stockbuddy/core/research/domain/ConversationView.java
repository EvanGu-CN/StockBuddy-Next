package com.stockbuddy.core.research.domain;

import java.time.LocalDateTime;

public record ConversationView(
        Long id,
        String title,
        String contextMarket,
        String contextSecid,
        Integer messageCount,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
