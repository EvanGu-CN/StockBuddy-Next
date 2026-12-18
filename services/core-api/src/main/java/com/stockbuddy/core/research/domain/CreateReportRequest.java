package com.stockbuddy.core.research.domain;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreateReportRequest(
        @NotBlank @Size(max = 200) String title,
        @Size(max = 500) String summary,
        @NotBlank String market,
        @NotBlank @Size(max = 20) String secid,
        /** Optional; defaults to IMPORT. VALUATION is rejected (read model only). */
        String sourceType,
        @NotBlank String contentMd,
        String citationsJson
) {
}
