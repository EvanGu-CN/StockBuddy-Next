package com.stockbuddy.core.research.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * M-05 research library valuation detail: a read-only projection of one {@code ai_valuations}
 * row owned by the caller. The row is never copied into {@code research_reports}, so this view
 * has no revision history and accepts no writes (no append, no delete).
 */
public record ValuationLibraryDetail(
        Long id,
        String market,
        String secid,
        String stockName,
        String currency,
        BigDecimal weightedValue,
        String uncertainty,
        String structureStatus,
        String scenariosJson,
        String citationsJson,
        String fullReportMd,
        String sanitizedHtml,
        String valuationMode,
        LocalDate dataAsOf,
        String engineVersion,
        Long watchlistStockId,
        String batchId,
        LocalDateTime createdAt,
        java.util.List<BigDecimal> referenceBuy,
        java.util.List<BigDecimal> referenceSell,
        String tickRule
) {
    public ValuationLibraryDetail(
            Long id, String market, String secid, String stockName, String currency,
            BigDecimal weightedValue, String uncertainty, String structureStatus,
            String scenariosJson, String citationsJson, String fullReportMd,
            String sanitizedHtml, String valuationMode, LocalDate dataAsOf,
            String engineVersion, Long watchlistStockId, String batchId, LocalDateTime createdAt) {
        this(id, market, secid, stockName, currency, weightedValue, uncertainty, structureStatus,
                scenariosJson, citationsJson, fullReportMd, sanitizedHtml, valuationMode, dataAsOf,
                engineVersion, watchlistStockId, batchId, createdAt,
                java.util.List.of(), java.util.List.of(), null);
    }
}
