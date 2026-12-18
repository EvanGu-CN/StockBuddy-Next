package com.stockbuddy.core.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDateTime;

/**
 * A watchlist tag. {@code usageCount} counts the caller's own non-deleted stocks only.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record TagView(Long id,
                      String name,
                      String color,
                      int sortOrder,
                      int usageCount,
                      LocalDateTime createdAt) {
}
