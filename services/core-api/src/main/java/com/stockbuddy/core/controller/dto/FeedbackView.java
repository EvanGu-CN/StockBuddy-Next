package com.stockbuddy.core.controller.dto;

import com.stockbuddy.core.domain.entity.AiFeedback;

import java.time.LocalDateTime;

public record FeedbackView(
        Long id,
        String targetType,
        String targetId,
        String market,
        String secid,
        String stockName,
        String rating,
        String reasonTag,
        String comment,
        String promptSnippet,
        String status,
        Long evalCaseId,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public static FeedbackView from(AiFeedback row) {
        return new FeedbackView(
                row.getId(),
                row.getTargetType(),
                row.getTargetId(),
                row.getMarket(),
                row.getSecid(),
                row.getStockName(),
                row.getRating(),
                row.getReasonTag(),
                row.getComment(),
                row.getPromptSnippet(),
                row.getStatus(),
                row.getEvalCaseId(),
                row.getCreatedAt(),
                row.getUpdatedAt()
        );
    }
}
