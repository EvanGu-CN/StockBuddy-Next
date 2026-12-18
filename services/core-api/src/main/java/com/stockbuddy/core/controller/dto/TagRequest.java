package com.stockbuddy.core.controller.dto;

/**
 * Create/update payload for a tag. {@code color} is a free-form CSS colour hint (e.g.
 * {@code "#38bdf8"}) stored as-is; a {@code null} field on update keeps the current value.
 */
public record TagRequest(String name, String color, Integer sortOrder) {
}
