package com.stockbuddy.core.controller.dto;

import com.stockbuddy.core.domain.entity.RagDocument;

import java.time.LocalDateTime;

public record RagDocumentView(
        Long id,
        String docUid,
        String market,
        String secid,
        String stockName,
        String fiscalPeriod,
        String sourceType,
        String title,
        String fileName,
        Integer pageCount,
        String status,
        LocalDateTime createdAt,
        boolean shared
) {

    public static RagDocumentView from(RagDocument document) {
        return new RagDocumentView(
                document.getId(), document.getDocUid(), document.getMarket(), document.getSecid(),
                document.getStockName(), document.getFiscalPeriod(), document.getSourceType(),
                document.getTitle(), document.getFileName(), document.getPageCount(),
                document.getStatus(), document.getCreatedAt(), document.getUserId() == null);
    }
}
