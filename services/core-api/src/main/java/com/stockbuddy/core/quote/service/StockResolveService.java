package com.stockbuddy.core.quote.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.mapper.StockMapper;
import com.stockbuddy.core.quote.client.QuoteUpstreamGateway;
import com.stockbuddy.core.quote.domain.ResolveCandidate;
import com.stockbuddy.core.quote.domain.ResolveResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Keyword → stock candidates.
 *
 * <p>The provider already drops ETFs, funds, convertible bonds and US listings. This
 * service adds the last line of defence (re-validating every {@code (market, secid)}
 * through {@link MarketValidator}) and marks which candidates are already in the
 * caller's own watchlist — that flag is per-user and never shared.
 *
 * <p>A company listed in both markets yields two independent candidates. They are never
 * merged, never de-duplicated by name and never given the other market's currency.
 */
@Service
public class StockResolveService {

    private static final Logger log = LoggerFactory.getLogger(StockResolveService.class);
    private static final int DEFAULT_LIMIT = 10;
    private static final int MAX_LIMIT = 20;

    private final QuoteUpstreamGateway upstreamGateway;
    private final StockMapper stockMapper;

    public StockResolveService(QuoteUpstreamGateway upstreamGateway, StockMapper stockMapper) {
        this.upstreamGateway = upstreamGateway;
        this.stockMapper = stockMapper;
    }

    public ResolveResult resolve(Long userId, String query, Integer limit) {
        String keyword = query == null ? "" : query.trim();
        if (keyword.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请输入公司名称或代码");
        }
        int capped = limit == null ? DEFAULT_LIMIT : Math.min(MAX_LIMIT, Math.max(1, limit));

        List<Map<String, Object>> rows;
        String health = ResolveResult.HEALTH_OK;
        try {
            rows = upstreamGateway.resolve(keyword, capped);
        } catch (RuntimeException ex) {
            // a search box must stay usable: explicit empty result, never a fabricated row
            log.warn("stock resolve upstream unavailable for '{}': {}", keyword, ex.toString());
            rows = List.of();
            health = ResolveResult.HEALTH_DOWN;
        }

        Set<String> owned = ownedKeys(userId);
        List<ResolveCandidate> items = new ArrayList<>(Math.min(rows.size(), capped));
        for (Map<String, Object> row : rows) {
            String market = text(row.get("market"));
            String secid = text(row.get("secid"));
            try {
                MarketValidator.validate(market, secid);
            } catch (BusinessException ex) {
                continue;
            }
            String currency = text(row.get("currency"));
            items.add(new ResolveCandidate(
                    market,
                    secid,
                    text(row.get("name")),
                    currency == null ? MarketValidator.currencyOf(market) : currency,
                    text(row.get("board")),
                    owned.contains(market + ":" + secid)));
            if (items.size() >= capped) {
                break;
            }
        }
        return new ResolveResult(keyword, health, items);
    }

    private Set<String> ownedKeys(Long userId) {
        Set<String> keys = new HashSet<>();
        if (userId == null) {
            return keys;
        }
        for (Stock stock : stockMapper.selectList(new LambdaQueryWrapper<Stock>()
                .eq(Stock::getUserId, userId))) {
            if (stock.getMarket() != null && stock.getSecid() != null) {
                keys.add(stock.getMarket() + ":" + stock.getSecid());
            }
        }
        return keys;
    }

    private String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }
}
