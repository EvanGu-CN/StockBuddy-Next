package com.stockbuddy.core.research.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/** 自选动态整条流：按披露时间倒序，并如实列出取数失败的标的。 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record WatchlistNewsFeedView(String source,
                                    String generatedAt,
                                    List<WatchlistNewsItemView> items,
                                    List<Failure> failures,
                                    int skipped,
                                    int perItem,
                                    String note) {

    public record Failure(String secid, String stockName, String reason) {
    }

    public WatchlistNewsFeedView {
        items = items == null ? List.of() : List.copyOf(items);
        failures = failures == null ? List.of() : List.copyOf(failures);
    }
}
