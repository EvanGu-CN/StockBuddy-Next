package com.stockbuddy.core.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.stockbuddy.core.company.domain.FinanceReview;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Watchlist row.
 *
 * <p>{@code groupName} stays for backward compatibility (the name of the first group by
 * {@code sort_order}), while {@code groups} / {@code tags} expose the full many-to-many
 * relations added in V7. Old clients that only read {@code groupName} keep working.
 *
 * <p>The trailing fields were added by F-06 and are only populated when the caller sends
 * {@code include=quote,decision,ai}; without {@code include} they stay {@code null} and the
 * response is behaviourally identical to the pre-F-06 contract.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record StockView(
        Long id,
        String name,
        String market,
        String secid,
        String currency,
        String groupName,
        int buyLevelsCount,
        int sellLevelsCount,
        BigDecimal buyPrice1,
        BigDecimal buyPrice2,
        BigDecimal buyPrice3,
        BigDecimal buyPrice4,
        BigDecimal buyPrice5,
        BigDecimal sellPrice1,
        BigDecimal sellPrice2,
        BigDecimal sellPrice3,
        BigDecimal sellPrice4,
        BigDecimal sellPrice5,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        List<GroupView> groups,
        List<TagView> tags,
        StockQuoteView quote,
        StockDecisionView decision,
        TradingSpaceView tradingSpace,
        FinanceReview financeReview,
        BigDecimal aiGapPct,
        LatestValuationView latestValuation) {

    public StockView {
        groups = groups == null ? List.of() : List.copyOf(groups);
        tags = tags == null ? List.of() : List.copyOf(tags);
    }
}
