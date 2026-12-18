package com.stockbuddy.core.controller.dto;

/**
 * Create/update payload for a group. On update a {@code null} field keeps the stored value;
 * a blank name is rejected so the unique key never collides on an empty string.
 */
public record GroupRequest(String name, Integer sortOrder) {
}
