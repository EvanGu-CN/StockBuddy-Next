package com.stockbuddy.core.controller.dto;

import java.util.List;

/**
 * Adds stocks to a group. Adding an existing member is a no-op, so the call is idempotent.
 */
public record GroupMembersRequest(List<Long> stockIds) {
}
