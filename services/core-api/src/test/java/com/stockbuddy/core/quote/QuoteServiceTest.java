package com.stockbuddy.core.quote;

import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.quote.domain.QuoteBatch;
import com.stockbuddy.core.quote.domain.QuoteSnapshot;
import com.stockbuddy.core.quote.domain.QuoteTarget;
import com.stockbuddy.core.quote.service.QuoteCache;
import com.stockbuddy.core.quote.service.QuoteService;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
class QuoteServiceTest {

    private static final QuoteTarget PING_AN = QuoteTarget.of("A_SHARE", "1.601318");
    private static final QuoteTarget TENCENT = QuoteTarget.of("HK_STOCK", "116.00700");

    @Autowired
    private QuoteService quoteService;

    @Autowired
    private QuoteCache quoteCache;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @MockBean
    private AiEngineClient aiEngineClient;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @BeforeEach
    void resetState() {
        reset(aiEngineClient);
        Set<String> keys = redisTemplate.keys("sb2:q:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    @Test
    void concurrentCallersCollapseIntoOneUpstreamCall() throws Exception {
        when(aiEngineClient.batchQuotes(any())).thenAnswer(invocation -> {
            Thread.sleep(250);
            return batch(snapshot("A_SHARE", "1.601318", "55.03", "CNY", "TENCENT"),
                    snapshot("HK_STOCK", "116.00700", "339.60", "HKD", "TENCENT"));
        });

        int callers = 6;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<QuoteBatch>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return quoteService.quotes(List.of(PING_AN, TENCENT));
                }));
            }
            start.countDown();
            for (Future<QuoteBatch> future : futures) {
                QuoteBatch batch = future.get();
                assertThat(batch.items()).hasSize(2);
                assertThat(batch.sourceHealth()).isEqualTo(QuoteBatch.HEALTH_OK);
                assertThat(batch.items().get(0).last()).isEqualTo("55.03");
                assertThat(batch.items().get(1).last()).isEqualTo("339.60");
            }
        } finally {
            pool.shutdownNow();
        }

        verify(aiEngineClient, times(1)).batchQuotes(any());
    }

    @Test
    void cacheHitDoesNotReachUpstream() {
        when(aiEngineClient.batchQuotes(any())).thenReturn(
                batch(snapshot("A_SHARE", "1.601318", "55.03", "CNY", "TENCENT")));

        QuoteBatch first = quoteService.quotes(List.of(PING_AN));
        QuoteBatch second = quoteService.quotes(List.of(PING_AN));

        assertThat(first.items().get(0).last()).isEqualTo("55.03");
        assertThat(second.items().get(0).last()).isEqualTo("55.03");
        assertThat(second.items().get(0).stale()).isFalse();
        verify(aiEngineClient, times(1)).batchQuotes(any());
    }

    @Test
    void aShareAndHkAreCachedUnderSeparateKeys() {
        when(aiEngineClient.batchQuotes(any())).thenReturn(
                batch(snapshot("A_SHARE", "1.601318", "55.03", "CNY", "TENCENT")));
        QuoteBatch a = quoteService.quotes(List.of(PING_AN));

        when(aiEngineClient.batchQuotes(any())).thenReturn(
                batch(snapshot("HK_STOCK", "116.00700", "339.60", "HKD", "TENCENT")));
        QuoteBatch hk = quoteService.quotes(List.of(TENCENT));

        assertThat(a.items().get(0).currency()).isEqualTo("CNY");
        assertThat(hk.items().get(0).currency()).isEqualTo("HKD");
        assertThat(quoteCache.cacheKey("A_SHARE", "1.601318"))
                .isNotEqualTo(quoteCache.cacheKey("HK_STOCK", "116.00700"));
        assertThat(redisTemplate.hasKey(quoteCache.cacheKey("A_SHARE", "1.601318"))).isTrue();
        assertThat(redisTemplate.hasKey(quoteCache.cacheKey("HK_STOCK", "116.00700"))).isTrue();
        verify(aiEngineClient, times(2)).batchQuotes(any());
    }

    @Test
    void totalUpstreamOutageReturnsNullPricesAndDownHealth() {
        when(aiEngineClient.batchQuotes(any()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "ai-engine unreachable"));

        QuoteBatch batch = quoteService.quotes(List.of(PING_AN, TENCENT));

        assertThat(batch.sourceHealth()).isEqualTo(QuoteBatch.HEALTH_DOWN);
        assertThat(batch.items()).hasSize(2);
        for (QuoteSnapshot item : batch.items()) {
            assertThat(item.last()).isNull();
            assertThat(item.pe()).isNull();
            assertThat(item.pb()).isNull();
            assertThat(item.marketCap()).isNull();
            assertThat(item.error()).isEqualTo("quote_unavailable");
        }
    }

    @Test
    void outageServesLastKnownGoodWithStaleFlag() {
        when(aiEngineClient.batchQuotes(any())).thenReturn(
                batch(snapshot("A_SHARE", "1.601318", "55.03", "CNY", "TENCENT")));
        QuoteBatch warm = quoteService.quotes(List.of(PING_AN));
        assertThat(warm.sourceHealth()).isEqualTo(QuoteBatch.HEALTH_OK);

        // expire the short-lived cache entry but keep the long-lived last-known-good one
        redisTemplate.delete(quoteCache.cacheKey("A_SHARE", "1.601318"));
        assertThat(redisTemplate.hasKey(quoteCache.lastGoodKey("A_SHARE", "1.601318"))).isTrue();

        reset(aiEngineClient);
        when(aiEngineClient.batchQuotes(any()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "all sources down"));

        QuoteBatch degraded = quoteService.quotes(List.of(PING_AN));

        assertThat(degraded.sourceHealth()).isEqualTo(QuoteBatch.HEALTH_DEGRADED);
        assertThat(degraded.items().get(0).last()).isEqualTo("55.03");
        assertThat(degraded.items().get(0).stale()).isTrue();
    }

    @Test
    void missingPriceFromUpstreamIsNeverFilledWithZero() {
        Map<String, Object> unpriced = snapshot("A_SHARE", "1.601318", null, "CNY", null);
        when(aiEngineClient.batchQuotes(any())).thenReturn(batch(unpriced));

        QuoteBatch result = quoteService.quotes(List.of(PING_AN));

        assertThat(result.items().get(0).last()).isNull();
        assertThat(result.sourceHealth()).isEqualTo(QuoteBatch.HEALTH_DOWN);
    }

    @Test
    void refreshBypassesTheCacheButStaysThrottled() {
        when(aiEngineClient.batchQuotes(any())).thenReturn(
                batch(snapshot("A_SHARE", "1.601318", "55.03", "CNY", "TENCENT")));
        quoteService.quotes(List.of(PING_AN));

        when(aiEngineClient.batchQuotes(any())).thenReturn(
                batch(snapshot("A_SHARE", "1.601318", "56.10", "CNY", "TENCENT")));
        QuoteBatch refreshed = quoteService.refresh(424242L, List.of(PING_AN));

        assertThat(refreshed.items().get(0).last()).isEqualTo("56.10");
        verify(aiEngineClient, times(2)).batchQuotes(any());

        boolean throttled = false;
        for (int i = 0; i < 5 && !throttled; i++) {
            try {
                quoteService.refresh(424242L, List.of(PING_AN));
            } catch (BusinessException ex) {
                throttled = ex.errorCode() == ErrorCode.RATE_LIMITED;
            }
        }
        assertThat(throttled).as("refresh must be throttled by the Redis Lua window").isTrue();
    }

    private static Map<String, Object> snapshot(String market, String secid, String last,
                                                String currency, String source) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("market", market);
        map.put("secid", secid);
        map.put("currency", currency);
        map.put("name", "示例");
        map.put("last", last);
        map.put("prevClose", "54.36");
        map.put("change", "0.67");
        map.put("changePct", "1.23");
        map.put("open", "54.50");
        map.put("high", "55.80");
        map.put("low", "54.10");
        map.put("pe", "9.80");
        map.put("pb", "1.05");
        map.put("marketCap", "1050000000000");
        map.put("floatMarketCap", null);
        map.put("dividendYield", null);
        map.put("turnoverRate", "0.42");
        map.put("source", source);
        map.put("asOf", "2026-12-04T10:15:00+08:00");
        map.put("stale", false);
        map.put("error", last == null ? "quote_unavailable" : null);
        return map;
    }

    @SafeVarargs
    private static Map<String, Object> batch(Map<String, Object>... items) {
        return Map.of("items", List.of(items), "sourceHealth", "OK", "asOf", "2026-12-04T10:15:00+08:00");
    }
}
