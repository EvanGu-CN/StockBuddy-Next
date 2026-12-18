package com.stockbuddy.core.company;

import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.company.service.ValuationHistoryService;
import com.stockbuddy.core.domain.entity.ValuationSnapshot;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Persistence contract of the daily PE/PB series: chunked batch insert, window replace
 * without duplicates, and reuse while the local copy is fresh and large enough.
 */
@SpringBootTest
@ActiveProfiles("test")
class ValuationHistoryStoreTest {

    private static final String MARKET = "A_SHARE";
    private static final String SECID = "1.601318";

    @Autowired
    private ValuationHistoryService historyService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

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
        jdbcTemplate.update("DELETE FROM valuation_snapshots");
    }

    @Test
    void fetchedSeriesIsPersistedThenServedFromDisk() {
        when(aiEngineClient.valuationHistory(any())).thenReturn(payload(80, "10.00"));

        List<ValuationSnapshot> first = historyService.series(MARKET, SECID, 5);
        assertThat(first).hasSize(80);
        assertThat(count()).isEqualTo(80);

        List<ValuationSnapshot> second = historyService.series(MARKET, SECID, 5);
        assertThat(second).hasSize(80);
        // fresh + enough samples -> the second read never touches upstream
        verify(aiEngineClient, times(1)).valuationHistory(any());
    }

    @Test
    void refreshRewritesTheWindowInsteadOfAppending() {
        when(aiEngineClient.valuationHistory(any())).thenReturn(payload(80, "10.00"));
        historyService.series(MARKET, SECID, 5);
        assertThat(count()).isEqualTo(80);

        // a forced refresh (fresh rows aged out) returns the same dates with new values
        jdbcTemplate.update("UPDATE valuation_snapshots SET created_at = ?",
                java.time.LocalDateTime.now().minusDays(30));
        when(aiEngineClient.valuationHistory(any())).thenReturn(payload(80, "12.00"));

        List<ValuationSnapshot> refreshed = historyService.series(MARKET, SECID, 5);

        assertThat(refreshed).hasSize(80);
        assertThat(count()).isEqualTo(80);
        assertThat(refreshed.get(0).getPeTtm()).isEqualByComparingTo("12");
        verify(aiEngineClient, times(2)).valuationHistory(any());
    }

    @Test
    void emptyUpstreamLeavesNoRowsAndNoError() {
        when(aiEngineClient.valuationHistory(any())).thenReturn(Map.of("items", List.of()));

        assertThat(historyService.series("HK_STOCK", "116.00700", 5)).isEmpty();
        assertThat(count()).isZero();
    }

    private int count() {
        Integer total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM valuation_snapshots", Integer.class);
        return total == null ? 0 : total;
    }

    private static Map<String, Object> payload(int count, String pe) {
        LocalDate start = LocalDate.parse("2026-09-30");
        List<Map<String, Object>> items = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tradeDate", start.minusDays(i).toString());
            row.put("peTtm", pe);
            row.put("pb", "1.10");
            row.put("close", "55.00");
            items.add(row);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("market", MARKET);
        payload.put("secid", SECID);
        payload.put("source", "EASTMONEY");
        payload.put("items", items);
        payload.put("error", null);
        return payload;
    }
}
