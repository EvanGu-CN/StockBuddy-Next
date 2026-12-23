package com.stockbuddy.core.controller.dto;

import java.util.List;

public record RagSyncResultView(
        String market,
        String secid,
        String stockName,
        int totalAvailable,
        int ingestedCount,
        int skippedCount,
        int failedCount,
        int elapsedMs,
        List<SyncedItem> synced,
        List<SyncedItem> skipped,
        List<FailedItem> failed
) {
    public record SyncedItem(
            String docUid,
            String title,
            String sourceType,
            String fiscalPeriod,
            Integer pageCount,
            Integer chunkCount,
            String reason
    ) {
    }

    public record FailedItem(
            String title,
            String sourceType,
            String fiscalPeriod,
            String error
    ) {
    }
}
