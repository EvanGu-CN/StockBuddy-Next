package com.stockbuddy.core.platform.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.domain.entity.Holding;
import com.stockbuddy.core.domain.entity.HoldingHealthReport;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.mapper.HoldingHealthReportMapper;
import com.stockbuddy.core.domain.mapper.HoldingMapper;
import com.stockbuddy.core.platform.domain.HealthRunRequest;
import com.stockbuddy.core.platform.domain.HoldingHealthReportView;
import com.stockbuddy.core.platform.domain.JobView;
import com.stockbuddy.core.portfolio.domain.CashAccountView;
import com.stockbuddy.core.portfolio.domain.HoldingView;
import com.stockbuddy.core.portfolio.service.PortfolioService;
import com.stockbuddy.core.quote.domain.QuoteBatch;
import com.stockbuddy.core.quote.domain.QuoteSnapshot;
import com.stockbuddy.core.quote.domain.QuoteTarget;
import com.stockbuddy.core.quote.service.QuoteService;
import com.stockbuddy.core.service.WatchlistService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Holding-health submission (H-05). The Java side builds a sanitised, read-only snapshot
 * (quantities, cost, weights, the user's own ladder distances) and hands it to the Python
 * runner through an {@code ai_jobs(HOLDING_HEALTH)} job. No API key, no other user's data.
 *
 * <p>The snapshot never contains a target price: only the already-stored buy/sell levels and
 * their distance to the current price.
 */
@Service
public class PortfolioHealthService {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final int QUOTE_CHUNK = 50;
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DISPLAY_TIME = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm");

    private final HoldingMapper holdingMapper;
    private final HoldingHealthReportMapper reportMapper;
    private final PortfolioService portfolioService;
    private final WatchlistService watchlistService;
    private final QuoteService quoteService;
    private final JobOrchestrationService jobService;

    @Value("${stockbuddy.jobs.holding-health-points:2}")
    private int holdingHealthPoints;

    public PortfolioHealthService(HoldingMapper holdingMapper, HoldingHealthReportMapper reportMapper,
                                  PortfolioService portfolioService, WatchlistService watchlistService,
                                  QuoteService quoteService, JobOrchestrationService jobService) {
        this.holdingMapper = holdingMapper;
        this.reportMapper = reportMapper;
        this.portfolioService = portfolioService;
        this.watchlistService = watchlistService;
        this.quoteService = quoteService;
        this.jobService = jobService;
    }

    public JobView submit(Long userId, HealthRunRequest request, String idempotencyKey) {
        List<Holding> holdings = holdingMapper.selectList(new LambdaQueryWrapper<Holding>()
                .eq(Holding::getUserId, userId)
                .gt(Holding::getQuantity, BigDecimal.ZERO));
        if (holdings.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "暂无可体检的持仓，请先录入持仓与流水");
        }
        Map<String, Object> snapshot = buildSnapshot(userId, holdings);
        if (request != null && request.note() != null && !request.note().isBlank()) {
            snapshot.put("userNote", request.note().trim());
        }
        String aiSource = request == null ? null : request.aiSource();
        boolean byok = "BYOK".equalsIgnoreCase(aiSource);
        int points = byok ? 0 : holdingHealthPoints;
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("snapshot", snapshot);
        return jobService.createJob(userId, "HOLDING_HEALTH", input,
                byok ? "BYOK" : "SITE", idempotencyKey, points, 6);
    }

    public List<HoldingHealthReportView> reports(Long userId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 50));
        return reportMapper.selectList(new LambdaQueryWrapper<HoldingHealthReport>()
                        .eq(HoldingHealthReport::getUserId, userId)
                        .orderByDesc(HoldingHealthReport::getCreatedAt)
                        .last("LIMIT " + safeLimit))
                .stream().map(report -> new HoldingHealthReportView(report.getId(), report.getJobId(),
                        report.getPromptVersion(), report.getModelName(), report.getReportMarkdown(),
                        report.getSanitizedHtml(), report.getCreatedAt()))
                .toList();
    }

    // ------------------------------------------------------------------ snapshot

    private Map<String, Object> buildSnapshot(Long userId, List<Holding> holdings) {
        PriceSnapshot priceSnapshot = prices(holdings);
        Map<String, BigDecimal> prices = priceSnapshot.prices();
        List<CashAccountView> cashAccounts = portfolioService.cash(userId);
        Map<String, BigDecimal> cash = new HashMap<>();
        for (CashAccountView account : cashAccounts) {
            cash.put(account.currency(), account.availableCash());
        }
        List<HoldingView> views = holdings.stream().map(portfolioService::toView).toList();

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("generatedAt", DISPLAY_TIME.format(LocalDateTime.now(ZONE)));
        snapshot.put("quotesAsOf", priceSnapshot.asOf());
        snapshot.put("note", "分币种独立分析，不做汇率折算；不使用任何买卖目标价。");
        List<Map<String, Object>> currencies = new ArrayList<>();
        for (String currency : List.of("CNY", "HKD")) {
            List<HoldingView> currencyHoldings = views.stream()
                    .filter(holding -> currency.equals(holding.currency()))
                    .toList();
            if (currencyHoldings.isEmpty() && cash.getOrDefault(currency, BigDecimal.ZERO).signum() == 0) {
                continue;
            }
            BigDecimal marketValue = BigDecimal.ZERO;
            BigDecimal costValue = BigDecimal.ZERO;
            boolean quoteMissing = false;
            List<Map<String, Object>> rows = new ArrayList<>();
            for (HoldingView holding : currencyHoldings) {
                BigDecimal price = prices.get(key(holding.market(), holding.secid()));
                if (price == null) {
                    quoteMissing = true;
                }
                BigDecimal value = price == null ? null
                        : holding.quantity().multiply(price).setScale(4, RoundingMode.HALF_UP);
                if (value != null) {
                    marketValue = marketValue.add(value);
                }
                costValue = costValue.add(holding.costValue());
                rows.add(holdingRow(userId, holding, price, value));
            }
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("currency", currency);
            block.put("cash", cash.getOrDefault(currency, BigDecimal.ZERO));
            block.put("costValue", costValue.setScale(4, RoundingMode.HALF_UP));
            block.put("marketValue", quoteMissing ? null : marketValue.setScale(4, RoundingMode.HALF_UP));
            block.put("quoteMissing", quoteMissing);
            block.put("holdings", rows);
            currencies.add(block);
        }
        snapshot.put("currencies", currencies);
        return snapshot;
    }

    private Map<String, Object> holdingRow(Long userId, HoldingView holding,
                                           BigDecimal price, BigDecimal marketValue) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("stockName", holding.stockName());
        row.put("market", holding.market());
        row.put("secid", holding.secid());
        row.put("currency", holding.currency());
        row.put("quantity", holding.quantity());
        row.put("averageCost", holding.averageCost());
        row.put("costValue", holding.costValue());
        row.put("targetWeightPct", holding.targetWeightPct());
        row.put("price", price);
        row.put("marketValue", marketValue);

        Stock stock = watchlistService.findActiveByKey(userId, holding.market(), holding.secid());
        if (stock != null) {
            row.put("buyLevelsCount", stock.getBuyLevelsCount());
            row.put("sellLevelsCount", stock.getSellLevelsCount());
            row.put("buy1", stock.getBuyPrice1());
            row.put("buy2", stock.getBuyPrice2());
            row.put("buy3", stock.getBuyPrice3());
            row.put("buy4", stock.getBuyPrice4());
            row.put("buy5", stock.getBuyPrice5());
            row.put("sell1", stock.getSellPrice1());
            row.put("sell2", stock.getSellPrice2());
            row.put("sell3", stock.getSellPrice3());
            row.put("sell4", stock.getSellPrice4());
            row.put("sell5", stock.getSellPrice5());
            row.put("distanceToBuy1Pct", distance(stock.getBuyPrice1(), price));
            row.put("distanceToSell1Pct", distance(stock.getSellPrice1(), price));
        }
        return row;
    }

    private PriceSnapshot prices(List<Holding> holdings) {
        List<QuoteTarget> targets = holdings.stream()
                .map(holding -> QuoteTarget.of(holding.getMarket(), holding.getSecid()))
                .toList();
        Map<String, BigDecimal> prices = new HashMap<>();
        String asOf = null;
        for (int start = 0; start < targets.size(); start += QUOTE_CHUNK) {
            int end = Math.min(start + QUOTE_CHUNK, targets.size());
            QuoteBatch batch = quoteService.quotes(targets.subList(start, end));
            if (batch.asOf() != null && (asOf == null || batch.asOf().compareTo(asOf) > 0)) {
                asOf = batch.asOf();
            }
            for (QuoteSnapshot snapshot : batch.items()) {
                if (snapshot.last() == null) {
                    continue;
                }
                try {
                    prices.put(key(snapshot.market(), snapshot.secid()), new BigDecimal(snapshot.last()));
                } catch (NumberFormatException ignored) {
                    // missing quote stays null
                }
            }
        }
        return new PriceSnapshot(prices, asOf);
    }

    private record PriceSnapshot(Map<String, BigDecimal> prices, String asOf) {
    }

    private BigDecimal distance(BigDecimal boundary, BigDecimal price) {
        if (boundary == null || price == null || price.signum() <= 0) {
            return null;
        }
        return boundary.divide(price, 8, RoundingMode.HALF_UP)
                .subtract(BigDecimal.ONE)
                .multiply(HUNDRED)
                .setScale(2, RoundingMode.HALF_UP);
    }

    private String key(String market, String secid) {
        return market + ":" + secid;
    }
}
