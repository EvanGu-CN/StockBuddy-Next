package com.stockbuddy.core.quote.client;

import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.quote.config.QuoteProperties;
import com.stockbuddy.core.quote.domain.KlineSeries;
import com.stockbuddy.core.quote.domain.QuoteSnapshot;
import com.stockbuddy.core.quote.domain.QuoteTarget;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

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
 * Signed calls to the Python ai-engine market-data contracts, each guarded by its own
 * Resilience4j breaker and a hard wall-clock timeout.
 *
 * <ul>
 *   <li>{@code /internal/v1/quotes/batch} — {@code quoteUpstream}; Tencent → Eastmoney
 *       failover and degradation to the last known good snapshot;</li>
 *   <li>{@code /internal/v1/quotes/kline} — {@code klineUpstream}; daily bars;</li>
 *   <li>{@code /internal/v1/stocks/resolve} — {@code resolveUpstream}; keyword lookup.</li>
 * </ul>
 *
 * <p>The gateway is a separate bean on purpose: the breaker annotation must go through a
 * Spring proxy, so it cannot be applied to a self-invoked method inside the service.
 */
@Component
public class QuoteUpstreamGateway {

    private final AiEngineClient aiEngineClient;
    private final QuoteProperties properties;
    private final ExecutorService executor;

    public QuoteUpstreamGateway(AiEngineClient aiEngineClient, QuoteProperties properties,
                                @Qualifier("quoteUpstreamExecutor") ExecutorService executor) {
        this.aiEngineClient = aiEngineClient;
        this.properties = properties;
        this.executor = executor;
    }

    @CircuitBreaker(name = "quoteUpstream")
    public List<QuoteSnapshot> fetch(List<QuoteTarget> targets) {
        if (targets.isEmpty()) {
            return List.of();
        }
        return await(executor.submit(() -> call(targets)), "行情上游超时");
    }

    @CircuitBreaker(name = "klineUpstream")
    public KlineSeries fetchKline(String market, String secid, String range) {
        return await(executor.submit(() -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("market", market);
            body.put("secid", secid);
            body.put("range", range);
            return KlineSeries.fromUpstream(aiEngineClient.kline(body), market, secid, range);
        }), properties.getKlineUpstreamTimeoutMs(), "K 线上游超时");
    }

    @CircuitBreaker(name = "resolveUpstream")
    public List<Map<String, Object>> resolve(String query, int limit) {
        return await(executor.submit(() -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("query", query);
            body.put("limit", limit);
            return parseCandidates(aiEngineClient.resolveStocks(body));
        }), "标的联想上游超时");
    }

    private <T> T await(Future<T> future, String timeoutMessage) {
        return await(future, properties.getUpstreamTimeoutMs(), timeoutMessage);
    }

    private <T> T await(Future<T> future, long timeoutMs, String timeoutMessage) {
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, timeoutMessage);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "上游调用被中断");
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (cause instanceof BusinessException businessException) {
                throw businessException;
            }
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "上游调用失败");
        }
    }

    private List<QuoteSnapshot> call(List<QuoteTarget> targets) {
        List<Map<String, String>> items = new ArrayList<>(targets.size());
        for (QuoteTarget target : targets) {
            items.add(Map.of("market", target.market(), "secid", target.secid()));
        }
        Map<String, Object> response = aiEngineClient.batchQuotes(Map.of("items", items));
        return parse(response);
    }

    @SuppressWarnings("unchecked")
    private List<QuoteSnapshot> parse(Map<String, Object> response) {
        if (response == null) {
            return List.of();
        }
        Object rawItems = response.get("items");
        if (!(rawItems instanceof List<?> list)) {
            return List.of();
        }
        List<QuoteSnapshot> snapshots = new ArrayList<>(list.size());
        for (Object element : list) {
            if (element instanceof Map<?, ?> map) {
                snapshots.add(QuoteSnapshot.fromUpstream((Map<String, Object>) map));
            }
        }
        return snapshots;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseCandidates(Map<String, Object> response) {
        if (response == null) {
            return List.of();
        }
        Object rawItems = response.get("items");
        if (!(rawItems instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> candidates = new ArrayList<>(list.size());
        for (Object element : list) {
            if (element instanceof Map<?, ?> map) {
                candidates.add((Map<String, Object>) map);
            }
        }
        return candidates;
    }
}
