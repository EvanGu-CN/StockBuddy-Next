package com.stockbuddy.core.platform.domain;

import jakarta.validation.constraints.Size;

/**
 * Submit a holding-health run. The holdings snapshot is built server-side; the caller only
 * chooses whether to spend site points or use BYOK.
 */
public record HealthRunRequest(
        String aiSource,
        @Size(max = 200) String note) {
}
