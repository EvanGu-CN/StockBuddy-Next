package com.stockbuddy.core.company.client;

import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.company.config.CompanyProperties;
import com.stockbuddy.core.company.domain.FxRate;
import com.stockbuddy.core.domain.entity.ValuationSnapshot;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Signed calls to the valuation-history and FX contracts, each guarded by the
 * {@code companyMarketUpstream} breaker and a hard wall-clock budget.
 *
 * <p>Separate bean on purpose: breaker annotations only work through a Spring proxy.
 */
@Component
public class CompanyMarketDataGateway {

    private final AiEngineClient aiEngineClient;
    private final CompanyProperties properties;
    private final ExecutorService executor;

    public CompanyMarketDataGateway(AiEngineClient aiEngineClient, CompanyProperties properties,
                                    @Qualifier("quoteUpstreamExecutor") ExecutorService executor) {
        this.aiEngineClient = aiEngineClient;
        this.properties = properties;
        this.executor = executor;
    }

    @CircuitBreaker(name = "companyMarketUpstream")
    public List<ValuationSnapshot> valuationHistory(String market, String secid, int years) {
        return await(executor.submit(() -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("market", market);
            body.put("secid", secid);
            body.put("years", years);
            return parseHistory(aiEngineClient.valuationHistory(body), market, secid);
        }));
    }

    @CircuitBreaker(name = "companyMarketUpstream")
    public FxRate hkdCny() {
        return await(executor.submit(() -> {
            Map<String, Object> response = aiEngineClient.fxRate(Map.of("base", "HKD", "quote", "CNY"));
            return parseFx(response);
        }));
    }

    private <T> T await(Future<T> future) {
        try {
            return future.get(properties.getUpstreamTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "公司市场数据上游超时");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "公司市场数据上游调用被中断");
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (cause instanceof BusinessException businessException) {
                throw businessException;
            }
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "公司市场数据上游调用失败");
        }
    }

    @SuppressWarnings("unchecked")
    private List<ValuationSnapshot> parseHistory(Map<String, Object> response, String market, String secid) {
        if (response == null) {
            return List.of();
        }
        Object rawItems = response.get("items");
        if (!(rawItems instanceof List<?> list)) {
            return List.of();
        }
        List<ValuationSnapshot> rows = new ArrayList<>(list.size());
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, Object> item = (Map<String, Object>) map;
            LocalDate tradeDate = date(item.get("tradeDate"));
            if (tradeDate == null) {
                continue;
            }
            ValuationSnapshot row = new ValuationSnapshot();
            row.setMarket(market);
            row.setSecid(secid);
            row.setTradeDate(tradeDate);
            row.setPeTtm(decimal(item.get("peTtm")));
            row.setPb(decimal(item.get("pb")));
            row.setSource("EASTMONEY");
            rows.add(row);
        }
        return rows;
    }

    private FxRate parseFx(Map<String, Object> response) {
        if (response == null) {
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "汇率上游返回为空");
        }
        BigDecimal rate = decimal(response.get("rate"));
        if (rate == null || rate.signum() <= 0) {
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "汇率上游未返回有效汇率");
        }
        return new FxRate(text(response.get("base")), text(response.get("quote")), rate,
                text(response.get("asOf")), false, text(response.get("source")));
    }

    private static LocalDate date(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return LocalDate.parse(String.valueOf(value).trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static BigDecimal decimal(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal bigDecimal) {
            return bigDecimal;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty() || "-".equals(text) || "--".equals(text)) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }
}
