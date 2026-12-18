package com.stockbuddy.core.service;

import com.stockbuddy.core.company.domain.FinanceReview;
import com.stockbuddy.core.company.service.FinanceReviewService;
import com.stockbuddy.core.controller.dto.LatestValuationView;
import com.stockbuddy.core.controller.dto.StockDecisionView;
import com.stockbuddy.core.controller.dto.StockQuoteView;
import com.stockbuddy.core.controller.dto.TradingSpaceView;
import com.stockbuddy.core.domain.engine.DecisionInput;
import com.stockbuddy.core.domain.engine.DecisionStatus;
import com.stockbuddy.core.domain.engine.DecisionStatusEngine;
import com.stockbuddy.core.domain.engine.TradingSpaceThresholds;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.mapper.AiValuationMapper;
import com.stockbuddy.core.domain.mapper.FundamentalSnapshotMapper;
import com.stockbuddy.core.domain.projection.FundamentalReportDateRow;
import com.stockbuddy.core.quote.domain.QuoteBatch;
import com.stockbuddy.core.quote.domain.QuoteSnapshot;
import com.stockbuddy.core.quote.domain.QuoteTarget;
import com.stockbuddy.core.quote.service.QuoteService;
import com.stockbuddy.core.settings.service.SettingsService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Computes the optional watchlist columns of F-06.
 *
 * <p>The service is deliberately opt-in: it returns an empty map unless {@code include}
 * asks for something, so the pre-F-06 list path keeps its exact behaviour and latency.
 *
 * <p>Quotes are fetched in chunks of the configured max (50) and missing prices stay
 * {@code null}; the decision engine then answers {@code INVALID} instead of pretending the
 * stock trades at zero.
 */
@Service
public class WatchlistEnrichmentService {

    private static final int QUOTE_CHUNK = 50;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final QuoteService quoteService;
    private final DecisionStatusEngine decisionEngine;
    private final SettingsService settingsService;
    private final AiValuationMapper valuationMapper;
    private final FundamentalSnapshotMapper fundamentalMapper;
    private final FinanceReviewService financeReviewService;

    public WatchlistEnrichmentService(QuoteService quoteService, DecisionStatusEngine decisionEngine,
                                      SettingsService settingsService, AiValuationMapper valuationMapper,
                                      FundamentalSnapshotMapper fundamentalMapper,
                                      FinanceReviewService financeReviewService) {
        this.quoteService = quoteService;
        this.decisionEngine = decisionEngine;
        this.settingsService = settingsService;
        this.valuationMapper = valuationMapper;
        this.fundamentalMapper = fundamentalMapper;
        this.financeReviewService = financeReviewService;
    }

    public Map<Long, WatchlistEnrichment> enrich(Long userId, List<Stock> stocks, WatchlistQuery query) {
        if (stocks == null || stocks.isEmpty() || query == null || !query.wantsAnyData()) {
            return Map.of();
        }
        Map<String, QuoteSnapshot> quotes = query.wantsQuote() ? fetchQuotes(stocks) : Map.of();
        Map<String, AiValuation> valuations = query.wantsAi() || query.wantsDecision()
                ? latestValuations(userId)
                : Map.of();
        Map<String, LocalDate> reportDates = query.wantsDecision()
                ? latestReportDates(stocks)
                : Map.of();
        TradingSpaceThresholds thresholds = query.wantsDecision()
                ? settingsService.tradingSpaceThresholds(userId)
                : TradingSpaceThresholds.DEFAULT;

        Map<Long, WatchlistEnrichment> result = new LinkedHashMap<>();
        for (Stock stock : stocks) {
            String key = stock.getMarket() + ":" + stock.getSecid();
            QuoteSnapshot quoteSnapshot = quotes.get(key);
            AiValuation valuation = valuations.get(key);
            BigDecimal price = DecisionStatusEngine.decimal(quoteSnapshot == null ? null : quoteSnapshot.last());
            BigDecimal weighted = valuation == null ? null : valuation.getWeightedValue();

            DecisionStatus decision = query.wantsDecision()
                    ? decisionEngine.evaluate(DecisionInput.of(stock, price, weighted, thresholds))
                    : null;

            StockQuoteView quoteView = query.wantsQuote() ? StockQuoteView.of(quoteSnapshot) : null;
            StockDecisionView decisionView = decision == null ? null : toDecisionView(stock, decision, price);
            TradingSpaceView spaceView = decision == null ? null : TradingSpaceView.of(decision.tradingSpace());
            FinanceReview review = query.wantsDecision()
                    ? financeReviewService.evaluate(stock, reportDates.get(key))
                    : null;
            BigDecimal aiGap = query.wantsAi()
                    ? (decision != null ? decision.aiGapPct() : decisionEngine.aiGapPct(price, weighted))
                    : null;
            LatestValuationView valuationView = query.wantsAi() ? toValuationView(valuation) : null;

            result.put(stock.getId(), new WatchlistEnrichment(quoteView, decisionView, spaceView,
                    review, aiGap, valuationView));
        }
        return result;
    }

    private Map<String, QuoteSnapshot> fetchQuotes(List<Stock> stocks) {
        List<QuoteTarget> targets = new ArrayList<>(stocks.size());
        for (Stock stock : stocks) {
            if (stock.getMarket() != null && stock.getSecid() != null) {
                targets.add(QuoteTarget.of(stock.getMarket(), stock.getSecid()));
            }
        }
        Map<String, QuoteSnapshot> quotes = new HashMap<>();
        for (int start = 0; start < targets.size(); start += QUOTE_CHUNK) {
            int end = Math.min(start + QUOTE_CHUNK, targets.size());
            QuoteBatch batch = quoteService.quotes(targets.subList(start, end));
            for (QuoteSnapshot snapshot : batch.items()) {
                if (snapshot.market() != null && snapshot.secid() != null) {
                    quotes.put(snapshot.market() + ":" + snapshot.secid(), snapshot);
                }
            }
        }
        return quotes;
    }

    private Map<String, AiValuation> latestValuations(Long userId) {
        Map<String, AiValuation> latest = new HashMap<>();
        for (AiValuation valuation : valuationMapper.selectLatestByUser(userId)) {
            latest.put(valuation.getMarket() + ":" + valuation.getSecid(), valuation);
        }
        return latest;
    }

    private Map<String, LocalDate> latestReportDates(List<Stock> stocks) {
        Map<String, Boolean> wanted = new HashMap<>();
        for (Stock stock : stocks) {
            wanted.put(stock.getMarket() + ":" + stock.getSecid(), Boolean.TRUE);
        }
        Map<String, LocalDate> dates = new HashMap<>();
        for (FundamentalReportDateRow row : fundamentalMapper.selectLatestReportDates()) {
            String key = row.getMarket() + ":" + row.getSecid();
            if (!wanted.containsKey(key) || row.getReportDate() == null) {
                continue;
            }
            LocalDate current = dates.get(key);
            if (current == null || row.getReportDate().isAfter(current)) {
                dates.put(key, row.getReportDate());
            }
        }
        return dates;
    }

    private StockDecisionView toDecisionView(Stock stock, DecisionStatus decision, BigDecimal price) {
        String nextType = null;
        Integer nextTier = null;
        int buyCount = clamp(stock.getBuyLevelsCount());
        int sellCount = clamp(stock.getSellLevelsCount());
        if (DecisionStatus.BUY_TRIGGERED.equals(decision.zone()) && decision.tier() != null) {
            if (decision.tier() < buyCount) {
                nextType = "buy";
                nextTier = decision.tier() + 1;
            } else {
                nextType = "sell";
                nextTier = 1;
            }
        } else if (DecisionStatus.SELL_TRIGGERED.equals(decision.zone()) && decision.tier() != null) {
            if (decision.tier() < sellCount) {
                nextType = "sell";
                nextTier = decision.tier() + 1;
            } else {
                nextType = "buy";
                nextTier = 1;
            }
        } else if (DecisionStatus.WAITING.equals(decision.zone())) {
            nextType = "buy";
            nextTier = 1;
        }
        return new StockDecisionView(decision.zone(), decision.tier(), decision.label(), decision.reason(),
                nextType, nextTier, decision.nextPrice(), decision.distancePct(),
                distancePct(stock.getBuyPrice1(), price), distancePct(stock.getSellPrice1(), price));
    }

    private LatestValuationView toValuationView(AiValuation valuation) {
        if (valuation == null) {
            return null;
        }
        return new LatestValuationView(valuation.getId(), valuation.getWeightedValue(),
                valuation.getCurrency(), valuation.getDataAsOf(), valuation.getUncertainty(),
                valuation.getStructureStatus(), valuation.getCreatedAt());
    }

    private int clamp(Integer value) {
        return value == null ? 0 : Math.min(5, Math.max(0, value));
    }

    /**
     * {@code (boundary / price - 1) × 100}; a missing price yields {@code null} instead of a
     * meaningless number.
     */
    private BigDecimal distancePct(BigDecimal boundary, BigDecimal price) {
        if (boundary == null || price == null || price.signum() <= 0) {
            return null;
        }
        return boundary.divide(price, 8, RoundingMode.HALF_UP)
                .subtract(BigDecimal.ONE)
                .multiply(HUNDRED)
                .setScale(2, RoundingMode.HALF_UP);
    }
}
