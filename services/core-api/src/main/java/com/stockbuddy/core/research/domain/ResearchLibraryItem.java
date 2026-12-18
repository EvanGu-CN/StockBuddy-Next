package com.stockbuddy.core.research.domain;

import java.time.LocalDateTime;

/**
 * Unified research library row. {@code id} is prefixed ({@code R:} / {@code V:}) because
 * the library is a read model over two tables: {@code research_reports} and the read-only
 * {@code ai_valuations} view (sourceType = VALUATION, never copied). {@code reportId} is null
 * for valuation rows and {@code valuationId} is null for report rows, so a caller can deep-link
 * either kind without parsing the prefix.
 */
public record ResearchLibraryItem(
        String id,
        Long reportId,
        Long valuationId,
        String sourceType,
        String title,
        String summary,
        String market,
        String secid,
        String status,
        Integer currentRevisionNo,
        Integer revisionCount,
        boolean readOnly,
        LocalDateTime createdAt
) {
}
