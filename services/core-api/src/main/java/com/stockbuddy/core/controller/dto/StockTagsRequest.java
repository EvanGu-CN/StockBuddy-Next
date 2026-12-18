package com.stockbuddy.core.controller.dto;

import java.util.List;

/**
 * Replaces the tag set of one stock: the request is the complete desired state, so an
 * empty list clears every tag. Unknown or foreign tag ids answer {@code 404}.
 */
public record StockTagsRequest(List<Long> tagIds) {
}
