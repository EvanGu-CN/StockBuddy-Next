package com.stockbuddy.core.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDateTime;

/**
 * A watchlist group. {@code memberCount} counts the caller's own non-deleted stocks only.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record GroupView(Long id,
                        String name,
                        int sortOrder,
                        int memberCount,
                        LocalDateTime createdAt) {
}
