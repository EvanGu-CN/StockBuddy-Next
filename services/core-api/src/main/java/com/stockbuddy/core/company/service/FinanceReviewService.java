package com.stockbuddy.core.company.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.company.domain.FinanceReview;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.entity.StockPriceHistory;
import com.stockbuddy.core.domain.mapper.AiValuationMapper;
import com.stockbuddy.core.domain.mapper.StockPriceHistoryMapper;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Computes the "财报待复核" verdict (design doc §7.2).
 *
 * <pre>
 * needed   = 最新财报 report_date > 最近档位变更日 且 存在有效买/卖档位
 * valOlder = 最新估值 data_as_of < 最新财报 report_date
 * </pre>
 *
 * <p>The ladder date is the newest {@code stock_price_history} row for that stock — the only
 * write path for tier changes — falling back to {@code stocks.updated_at} and then
 * {@code stocks.created_at}. Nothing is rewritten: the verdict is advisory.
 */
@Service
public class FinanceReviewService {

    private final StockPriceHistoryMapper historyMapper;
    private final AiValuationMapper valuationMapper;

    public FinanceReviewService(StockPriceHistoryMapper historyMapper, AiValuationMapper valuationMapper) {
        this.historyMapper = historyMapper;
        this.valuationMapper = valuationMapper;
    }

    public FinanceReview evaluate(Stock stock, LocalDate latestReportDate) {
        if (stock == null) {
            return FinanceReview.notApplicable("标的不存在");
        }
        LocalDateTime ladderAt = ladderChangedAt(stock);
        String ladderDate = ladderAt == null ? null : ladderAt.toLocalDate().toString();
        boolean hasLevels = hasEffectiveLevels(stock);

        if (latestReportDate == null) {
            return new FinanceReview(false, null, ladderDate, false, "暂无财报数据");
        }
        if (!hasLevels) {
            return new FinanceReview(false, latestReportDate.toString(), ladderDate, false,
                    "尚未配置有效买卖档位，无需复核");
        }

        boolean needed = ladderAt != null && latestReportDate.isAfter(ladderAt.toLocalDate());
        LocalDate valuationAsOf = latestValuationAsOf(stock);
        boolean valOlder = valuationAsOf != null && valuationAsOf.isBefore(latestReportDate);

        StringBuilder reason = new StringBuilder();
        if (needed) {
            reason.append("最新财报 ").append(latestReportDate)
                    .append(" 晚于档位变更 ").append(ladderDate)
                    .append("，建议复核买卖档位");
        } else {
            reason.append("档位已覆盖最新财报（").append(latestReportDate).append("）");
        }
        if (valOlder) {
            reason.append("；最新估值数据日 ").append(valuationAsOf)
                    .append(" 早于财报，建议重新估值");
        }

        return new FinanceReview(needed, latestReportDate.toString(), ladderDate, valOlder, reason.toString());
    }

    /** A tier only counts when both sides are enabled and their first price is present. */
    public boolean hasEffectiveLevels(Stock stock) {
        int buyCount = stock.getBuyLevelsCount() == null ? 0 : stock.getBuyLevelsCount();
        int sellCount = stock.getSellLevelsCount() == null ? 0 : stock.getSellLevelsCount();
        return buyCount >= 1 && sellCount >= 1
                && stock.getBuyPrice1() != null && stock.getSellPrice1() != null;
    }

    public LocalDateTime ladderChangedAt(Stock stock) {
        List<StockPriceHistory> rows = historyMapper.selectList(new LambdaQueryWrapper<StockPriceHistory>()
                .eq(StockPriceHistory::getStockId, stock.getId())
                .eq(StockPriceHistory::getUserId, stock.getUserId())
                .orderByDesc(StockPriceHistory::getCreatedAt)
                .orderByDesc(StockPriceHistory::getId)
                .last("LIMIT 1"));
        if (!rows.isEmpty() && rows.get(0).getCreatedAt() != null) {
            return rows.get(0).getCreatedAt();
        }
        if (stock.getUpdatedAt() != null) {
            return stock.getUpdatedAt();
        }
        return stock.getCreatedAt();
    }

    private LocalDate latestValuationAsOf(Stock stock) {
        List<AiValuation> rows = valuationMapper.selectList(new LambdaQueryWrapper<AiValuation>()
                .eq(AiValuation::getUserId, stock.getUserId())
                .eq(AiValuation::getMarket, stock.getMarket())
                .eq(AiValuation::getSecid, stock.getSecid())
                .orderByDesc(AiValuation::getCreatedAt)
                .orderByDesc(AiValuation::getId)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0).getDataAsOf();
    }
}
