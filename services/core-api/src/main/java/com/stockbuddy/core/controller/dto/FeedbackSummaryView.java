package com.stockbuddy.core.controller.dto;

import java.util.List;

public record FeedbackSummaryView(
        long totalCount,
        long upCount,
        long downCount,
        long promotedCount,
        List<FeedbackView> items
) {
}
