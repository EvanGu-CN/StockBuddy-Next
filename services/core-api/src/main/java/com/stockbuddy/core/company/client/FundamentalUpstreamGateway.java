package com.stockbuddy.core.company.client;

import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.company.config.CompanyProperties;
import com.stockbuddy.core.company.domain.FundamentalPeriodView;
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
 * Signed call to {@code /internal/v1/company/fundamentals}, guarded by the
 * {@code fundamentalsUpstream} breaker and a hard wall-clock budget.
 *
 * <p>The gateway is a separate bean so the breaker annotation goes through a Spring proxy.
 */
@Component
public class FundamentalUpstreamGateway {

    private final AiEngineClient aiEngineClient;
    private final CompanyProperties properties;
    private final ExecutorService executor;

    public FundamentalUpstreamGateway(AiEngineClient aiEngineClient, CompanyProperties properties,
                                      @Qualifier("quoteUpstreamExecutor") ExecutorService executor) {
        this.aiEngineClient = aiEngineClient;
        this.properties = properties;
        this.executor = executor;
    }

    @CircuitBreaker(name = "fundamentalsUpstream")
    public List<FundamentalPeriodView> fetch(String market, String secid, int limit) {
        return await(executor.submit(() -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("market", market);
            body.put("secid", secid);
            body.put("limit", limit);
            return parse(aiEngineClient.fundamentals(body));
        }));
    }

    private List<FundamentalPeriodView> await(Future<List<FundamentalPeriodView>> future) {
        try {
            return future.get(properties.getUpstreamTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "财务数据上游超时");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "财务数据上游调用被中断");
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (cause instanceof BusinessException businessException) {
                throw businessException;
            }
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "财务数据上游调用失败");
        }
    }

    @SuppressWarnings("unchecked")
    private List<FundamentalPeriodView> parse(Map<String, Object> response) {
        if (response == null) {
            return List.of();
        }
        Object rawItems = response.get("items");
        if (!(rawItems instanceof List<?> list)) {
            return List.of();
        }
        List<FundamentalPeriodView> periods = new ArrayList<>(list.size());
        for (Object element : list) {
            if (element instanceof Map<?, ?> map) {
                FundamentalPeriodView period = FundamentalPeriodView.fromUpstream((Map<String, Object>) map);
                if (period.usable()) {
                    periods.add(period);
                }
            }
        }
        return periods;
    }
}
