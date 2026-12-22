package com.stockbuddy.core.quote.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.domain.entity.FundamentalSnapshot;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.mapper.AiValuationMapper;
import com.stockbuddy.core.domain.mapper.FundamentalSnapshotMapper;
import com.stockbuddy.core.domain.mapper.StockMapper;
import com.stockbuddy.core.quote.client.QuoteUpstreamGateway;
import com.stockbuddy.core.quote.domain.KlineOverlay;
import com.stockbuddy.core.quote.domain.KlineRange;
import com.stockbuddy.core.quote.domain.KlineSeries;
import com.stockbuddy.core.quote.domain.KlineView;
import com.stockbuddy.core.quote.domain.LadderLevel;
import com.stockbuddy.core.quote.domain.ValuationOverlay;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * K-line assembly.
 *
 * <pre>
 * sb2:k:{market}:{secid}:{range} hit ──▶ public series (shared by every user)
 * miss ──▶ Python /internal/v1/quotes/kline ──▶ cache only when usable
 * overlay ──▶ current user's effective ladder + latest AI valuation band (never cached)
 * </pre>
 *
 * <p>The public series and the private overlay are two separate objects: the cache only
 * ever sees {@link KlineSeries}, so one user's price tiers can never be served to another.
 */
@Service
public class KlineService {

    private static final Logger log = LoggerFactory.getLogger(KlineService.class);

    private final KlineCache cache;
    private final QuoteUpstreamGateway upstreamGateway;
    private final StockMapper stockMapper;
    private final AiValuationMapper valuationMapper;
    private final FundamentalSnapshotMapper fundamentalMapper;
    private final ObjectMapper objectMapper;
    private final MarketSession marketSession;

    public KlineService(KlineCache cache, QuoteUpstreamGateway upstreamGateway, StockMapper stockMapper,
                        AiValuationMapper valuationMapper, FundamentalSnapshotMapper fundamentalMapper,
                        ObjectMapper objectMapper, MarketSession marketSession) {
        this.cache = cache;
        this.upstreamGateway = upstreamGateway;
        this.stockMapper = stockMapper;
        this.valuationMapper = valuationMapper;
        this.fundamentalMapper = fundamentalMapper;
        this.objectMapper = objectMapper;
        this.marketSession = marketSession;
    }

    public KlineView kline(Long userId, String market, String secid, String range) {
        MarketValidator.validate(market, secid);
        KlineRange window = KlineRange.from(range);
        KlineSeries series = cache.get(market, secid, window.code())
                .orElseGet(() -> load(market, secid, window));
        return KlineView.of(series, overlay(userId, market, secid));
    }

    /** Upstream exhaustion degrades to an explicit {@code DOWN} series — never a 5xx, never a fake bar. */
    private KlineSeries load(String market, String secid, KlineRange window) {
        try {
            KlineSeries series = upstreamGateway.fetchKline(market, secid, window.code());
            cache.put(series);
            return series;
        } catch (RuntimeException ex) {
            log.warn("kline upstream unavailable for {}:{} {}: {}", market, secid, window.code(), ex.toString());
            return KlineSeries.down(market, secid, window.code(), marketSession.now().toString());
        }
    }

    private KlineOverlay overlay(Long userId, String market, String secid) {
        Stock stock = findStock(userId, market, secid);
        AiValuation valuation = findLatestValuation(userId, market, secid);
        List<String> reportDates = reportDates(market, secid);
        if (stock == null && valuation == null && reportDates.isEmpty()) {
            return null;
        }
        return new KlineOverlay(
                stock == null ? null : stock.getId(),
                stock == null ? null : stock.getName(),
                stock == null ? 0 : enabledCount(stock.getBuyLevelsCount()),
                stock == null ? 0 : enabledCount(stock.getSellLevelsCount()),
                levels(stock, true),
                levels(stock, false),
                valuationOverlay(valuation),
                reportDates);
    }

    /**
     * Reporting-period end dates already persisted for this entity, newest first.
     * Reads the local snapshot only: a chart overlay must never wait on (or call) upstream.
     */
    private List<String> reportDates(String market, String secid) {
        List<FundamentalSnapshot> rows = fundamentalMapper.selectList(new LambdaQueryWrapper<FundamentalSnapshot>()
                .select(FundamentalSnapshot::getReportDate)
                .eq(FundamentalSnapshot::getMarket, market)
                .eq(FundamentalSnapshot::getSecid, secid)
                .orderByDesc(FundamentalSnapshot::getReportDate)
                .last("LIMIT 12"));
        return rows.stream()
                .map(FundamentalSnapshot::getReportDate)
                .filter(Objects::nonNull)
                .map(LocalDate::toString)
                .distinct()
                .toList();
    }

    private Stock findStock(Long userId, String market, String secid) {
        List<Stock> rows = stockMapper.selectList(new LambdaQueryWrapper<Stock>()
                .eq(Stock::getUserId, userId)
                .eq(Stock::getMarket, market)
                .eq(Stock::getSecid, secid)
                .orderByDesc(Stock::getId)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private AiValuation findLatestValuation(Long userId, String market, String secid) {
        List<AiValuation> rows = valuationMapper.selectList(new LambdaQueryWrapper<AiValuation>()
                .eq(AiValuation::getUserId, userId)
                .eq(AiValuation::getMarket, market)
                .eq(AiValuation::getSecid, secid)
                .orderByDesc(AiValuation::getCreatedAt)
                .orderByDesc(AiValuation::getId)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Only the enabled tiers are drawn; dormant prices stay in the database untouched. */
    private List<LadderLevel> levels(Stock stock, boolean buy) {
        if (stock == null) {
            return List.of();
        }
        List<BigDecimal> prices = buy
                ? Arrays.asList(stock.getBuyPrice1(), stock.getBuyPrice2(), stock.getBuyPrice3(),
                stock.getBuyPrice4(), stock.getBuyPrice5())
                : Arrays.asList(stock.getSellPrice1(), stock.getSellPrice2(), stock.getSellPrice3(),
                stock.getSellPrice4(), stock.getSellPrice5());
        int count = enabledCount(buy ? stock.getBuyLevelsCount() : stock.getSellLevelsCount());
        List<LadderLevel> levels = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            BigDecimal price = prices.get(index);
            if (price != null && price.signum() > 0) {
                levels.add(new LadderLevel(index + 1, price.toPlainString()));
            }
        }
        return levels;
    }

    private int enabledCount(Integer count) {
        if (count == null) {
            return 0;
        }
        return Math.min(5, Math.max(0, count));
    }

    /**
     * The band is read from the stored valuation's structured scenarios (bear/base/bull).
     * A degraded report without scenarios yields a valuation object with null members
     * instead of an invented range.
     */
    private ValuationOverlay valuationOverlay(AiValuation valuation) {
        if (valuation == null) {
            return null;
        }
        String low = null;
        String mid = null;
        String high = null;
        JsonNode scenarios = readScenarios(valuation.getScenariosJson());
        for (JsonNode scenario : scenarios) {
            String name = scenario.path("name").asText("").toLowerCase(Locale.ROOT);
            String value = decimal(scenario.path("value"));
            switch (name) {
                case "bear" -> low = value;
                case "base" -> mid = value;
                case "bull" -> high = value;
                default -> {
                    // unknown scenario names are ignored, never mapped onto a band edge
                }
            }
        }
        LocalDate dataAsOf = valuation.getDataAsOf();
        return new ValuationOverlay(valuation.getId(), plain(valuation.getWeightedValue()),
                low, mid, high, dataAsOf == null ? null : dataAsOf.toString(), valuation.getCurrency());
    }

    private JsonNode readScenarios(String json) {
        if (json == null || json.isBlank()) {
            return objectMapper.createArrayNode();
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            // H2 JSON columns wrap string payloads as JSON string scalars; unwrap once.
            if (node != null && node.isTextual()) {
                node = objectMapper.readTree(node.asText());
            }
            if (node == null) {
                return objectMapper.createArrayNode();
            }
            if (node.isArray()) {
                return node;
            }
            JsonNode scenarios = node.path("scenarios");
            return scenarios.isArray() ? scenarios : objectMapper.createArrayNode();
        } catch (Exception ex) {
            log.debug("valuation scenarios unreadable: {}", ex.toString());
            return objectMapper.createArrayNode();
        }
    }

    private String decimal(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        try {
            BigDecimal value = node.isNumber() ? node.decimalValue() : new BigDecimal(node.asText());
            return value.toPlainString();
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String plain(BigDecimal value) {
        return value == null ? null : value.toPlainString();
    }
}
