package com.stockbuddy.core.market;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.market.client.MarketUpstreamGateway;
import com.stockbuddy.core.market.domain.IndexQuoteView;
import com.stockbuddy.core.market.domain.IndexValuationView;
import com.stockbuddy.core.market.domain.MarketSectorView;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MarketControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @MockBean
    private MarketUpstreamGateway marketUpstreamGateway;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @BeforeEach
    void clearState() {
        reset(marketUpstreamGateway);
        Set<String> keys = redisTemplate.keys("sb2:mkt:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
        // the H2 schema is shared by every test in this context: start from an empty snapshot
        jdbcTemplate.update("DELETE FROM market_index_quotes");
        jdbcTemplate.update("DELETE FROM index_valuation_daily");
        jdbcTemplate.update("DELETE FROM market_breadth_daily");
        jdbcTemplate.update("DELETE FROM market_sector_daily");
    }

    @Test
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(get("/api/v2/market/overview"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void overviewSplitsDomesticAndExternalIndices() throws Exception {
        String token = registerAndLogin();
        when(marketUpstreamGateway.indices(any())).thenReturn(List.of(
                quote("000001", "1.000001", "CN", "上证指数", "CNY", "3618.69"),
                quote("HSI", "100.HSI", "HK", "恒生指数", "HKD", "19845.30")));
        when(marketUpstreamGateway.breadth(anyString())).thenReturn(breadth());
        when(marketUpstreamGateway.sectors(anyInt())).thenReturn(sectors());

        mockMvc.perform(get("/api/v2/market/overview").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.indices.status").value("OK"))
                .andExpect(jsonPath("$.data.indices.data.length()").value(2))
                .andExpect(jsonPath("$.data.external.data.length()").value(1))
                .andExpect(jsonPath("$.data.external.data[0].code").value("HSI"))
                .andExpect(jsonPath("$.data.breadth.status").value("OK"))
                .andExpect(jsonPath("$.data.breadth.data.up").value(130))
                .andExpect(jsonPath("$.data.sectors.data.gainers[0].code").value("BK1575"))
                .andExpect(jsonPath("$.data.coverage.data.unavailable.length()").value(4));
    }

    @Test
    void oneFailingSourceNeverBlanksTheOtherSections() throws Exception {
        String token = registerAndLogin();
        when(marketUpstreamGateway.indices(any())).thenReturn(List.of(
                quote("000001", "1.000001", "CN", "上证指数", "CNY", "3618.69")));
        when(marketUpstreamGateway.breadth(anyString()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "all sources down"));
        when(marketUpstreamGateway.sectors(anyInt())).thenReturn(sectors());

        mockMvc.perform(get("/api/v2/market/overview").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.indices.status").value("OK"))
                .andExpect(jsonPath("$.data.breadth.status").value("DOWN"))
                .andExpect(jsonPath("$.data.breadth.error").value("all sources down"))
                .andExpect(jsonPath("$.data.sectors.status").value("OK"));
    }

    @Test
    void aFailingSourceIsReusedInsteadOfRetriedOnEveryRequest() throws Exception {
        String token = registerAndLogin();
        when(marketUpstreamGateway.indices(any()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "index_quote_unavailable"));
        when(marketUpstreamGateway.breadth(anyString())).thenReturn(breadth());
        when(marketUpstreamGateway.sectors(anyInt())).thenReturn(sectors());

        // 第一次：真实降级，状态与原因如实返回
        mockMvc.perform(get("/api/v2/market/overview").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.indices.status").value("DOWN"))
                .andExpect(jsonPath("$.data.indices.error").value("index_quote_unavailable"));

        // 第二次：同一故障窗口内复用降级视图，不再排队等一次上游超时
        mockMvc.perform(get("/api/v2/market/overview").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.indices.status").value("DOWN"))
                .andExpect(jsonPath("$.data.indices.error").value("index_quote_unavailable"));

        verify(marketUpstreamGateway, times(1)).indices(any());
    }

    @Test
    void aLaterOutageServesThePersistedSnapshotAsStale() throws Exception {
        String token = registerAndLogin();
        when(marketUpstreamGateway.indices(any())).thenReturn(List.of(
                quote("000001", "1.000001", "CN", "上证指数", "CNY", "3618.69")));
        when(marketUpstreamGateway.breadth(anyString())).thenReturn(breadth());
        when(marketUpstreamGateway.sectors(anyInt())).thenReturn(sectors());

        mockMvc.perform(get("/api/v2/market/overview").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.breadth.status").value("OK"))
                .andExpect(jsonPath("$.data.breadth.stale").value(false));

        // drop every cache entry, then break the source: the persisted snapshot must survive
        Set<String> keys = redisTemplate.keys("sb2:mkt:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
        when(marketUpstreamGateway.breadth(anyString()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "all sources down"));

        mockMvc.perform(get("/api/v2/market/overview").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.breadth.status").value("OK"))
                .andExpect(jsonPath("$.data.breadth.stale").value(true))
                .andExpect(jsonPath("$.data.breadth.error").value("all sources down"))
                .andExpect(jsonPath("$.data.breadth.data.up").value(130));
    }

    @Test
    void unknownIndexCodeIsRejectedWith400() throws Exception {
        String token = registerAndLogin();
        mockMvc.perform(get("/api/v2/market/indices/1.601318/valuation-percentile")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(get("/api/v2/market/indices/000300/valuation-percentile")
                        .param("window", "2y")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void valuationPercentileIsComputedFromTheFetchedSeries() throws Exception {
        String token = registerAndLogin();
        when(marketUpstreamGateway.indexValuation(anyString(), anyInt())).thenReturn(
                new MarketUpstreamGateway.ValuationUpstream("CSINDEX", "2026-12-05T17:30:00+08:00",
                        null, List.of(
                        new IndexValuationView.SeriesPoint("2026-12-01", new BigDecimal("4000"), new BigDecimal("10")),
                        new IndexValuationView.SeriesPoint("2026-12-02", new BigDecimal("4001"), new BigDecimal("12")),
                        new IndexValuationView.SeriesPoint("2026-12-03", new BigDecimal("4002"), new BigDecimal("12")),
                        new IndexValuationView.SeriesPoint("2026-12-04", new BigDecimal("4003"), new BigDecimal("20")))));

        mockMvc.perform(get("/api/v2/market/indices/000300/valuation-percentile")
                        .param("window", "5y")
                        .param("refresh", "true")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.indexCode").value("000300"))
                .andExpect(jsonPath("$.data.status").value("INSUFFICIENT_SAMPLES"))
                .andExpect(jsonPath("$.data.percentile").doesNotExist())
                .andExpect(jsonPath("$.data.sampleCount").value(4))
                .andExpect(jsonPath("$.data.current").value(20));
    }

    @Test
    void refreshIsThrottled() throws Exception {
        String token = registerAndLogin();
        when(marketUpstreamGateway.indices(any())).thenReturn(List.of(
                quote("000001", "1.000001", "CN", "上证指数", "CNY", "3618.69")));
        when(marketUpstreamGateway.breadth(anyString())).thenReturn(breadth());
        when(marketUpstreamGateway.sectors(anyInt())).thenReturn(sectors());
        when(marketUpstreamGateway.indexValuation(anyString(), anyInt())).thenReturn(
                new MarketUpstreamGateway.ValuationUpstream("CSINDEX", "2026-12-05T17:30:00+08:00",
                        "index_valuation_unavailable", List.of()));

        mockMvc.perform(post("/api/v2/market/refresh").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        int throttled = 0;
        for (int i = 0; i < 4; i++) {
            MvcResult result = mockMvc.perform(post("/api/v2/market/refresh")
                    .header("Authorization", "Bearer " + token)).andReturn();
            if (result.getResponse().getStatus() == 429) {
                throttled++;
            }
        }
        assertThat(throttled).isGreaterThan(0);
        mockMvc.perform(post("/api/v2/market/refresh").header("Authorization", "Bearer " + token))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
    }

    // ------------------------------------------------------------------ fixtures

    private static IndexQuoteView quote(String code, String emSecid, String region, String name,
                                        String currency, String last) {
        return new IndexQuoteView(code, emSecid, region, name, currency, new BigDecimal(last),
                new BigDecimal("-45.33"), new BigDecimal("-1.24"), new BigDecimal("3685.62"),
                new BigDecimal("3685.62"), new BigDecimal("3607.62"), new BigDecimal("3664.02"),
                new BigDecimal("934160268199.5"), "2026-12-04T16:11:57+08:00", null);
    }

    private static MarketUpstreamGateway.BreadthUpstream breadth() {
        return new MarketUpstreamGateway.BreadthUpstream("EASTMONEY", "2026-12-05T10:00:00+08:00",
                "2026-12-04", 250, 130, 115, 5, 0, 37, 57, "PAGE_BINARY_SEARCH", null);
    }

    private static MarketUpstreamGateway.SectorUpstream sectors() {
        MarketSectorView.SectorRow row = new MarketSectorView.SectorRow("BK1575", "白酒Ⅲ", 1,
                new BigDecimal("4435.85"), new BigDecimal("2.13"), new BigDecimal("2762712704000"),
                new BigDecimal("926318928.0"));
        return new MarketUpstreamGateway.SectorUpstream("EASTMONEY", "2026-12-05T10:00:00+08:00",
                null, List.of(row), List.of(row), List.of(row));
    }

    private String registerAndLogin() throws Exception {
        String username = "mk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode node = objectMapper.readTree(result.getResponse().getContentAsString());
        return node.path("data").path("token").asText();
    }
}
