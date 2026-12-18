package com.stockbuddy.core.research.domain;

import java.time.LocalDateTime;

public record RevisionView(
        Long id,
        Long reportId,
        Integer revisionNo,
        String contentMd,
        String contentHash,
        String citationsJson,
        String engineVersion,
        String modelName,
        LocalDateTime createdAt
) {
}
