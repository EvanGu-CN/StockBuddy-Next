package com.stockbuddy.core.research.domain;

import jakarta.validation.constraints.Size;

/**
 * Both fields optional: a free conversation without a bound company is allowed, but the
 * pair must be consistent when provided (validated in the service).
 */
public record CreateConversationRequest(
        @Size(max = 120) String title,
        String market,
        @Size(max = 20) String secid
) {
}
