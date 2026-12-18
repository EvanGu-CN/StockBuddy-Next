package com.stockbuddy.core.research.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * 自选动态：一条公告/新闻 + 四行可追溯摘要。
 *
 * <p>四行摘要的每个字段都来自上游原文（标题、事件类型、披露时间、金额原文），不做模型生成，
 * 也不把「标题里没有金额」补成 0。
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record WatchlistNewsItemView(String market,
                                    String secid,
                                    String stockName,
                                    String title,
                                    String eventType,
                                    String eventLabel,
                                    String publishedAt,
                                    String keyAmount,
                                    String url,
                                    List<String> digest) {

    public WatchlistNewsItemView {
        digest = digest == null ? List.of() : List.copyOf(digest);
    }
}
