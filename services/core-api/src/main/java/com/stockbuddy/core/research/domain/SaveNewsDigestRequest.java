package com.stockbuddy.core.research.domain;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 把一条公告存为成果（NEWS_DIGEST）。字段与 {@link WatchlistNewsItemView} 对齐。 */
public record SaveNewsDigestRequest(
        @NotBlank @Size(max = 20) String market,
        @NotBlank @Size(max = 20) String secid,
        @NotBlank @Size(max = 60) String stockName,
        @NotBlank @Size(max = 200) String title,
        String eventType,
        String publishedAt,
        String keyAmount,
        @Size(max = 500) String url
) {
}
