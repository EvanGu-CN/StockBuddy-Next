package com.stockbuddy.core.controller.dto;

public record SubmitFeedbackRequest(
        String targetType,
        String targetId,
        String market,
        String secid,
        String stockName,
        String rating,
        String reasonTag,
        String comment,
        String promptSnippet
) {
}
