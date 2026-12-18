package com.stockbuddy.core.quote;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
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
class KlineControllerTest {

    private static final String KLINE_PATH = "/api/v2/quotes/A_SHARE/1.601318/kline";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StringRedisTemplate redisTemplate;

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
    void clearKlineCache() {
        reset(aiEngineClient);
        Set<String> keys = redisTemplate.keys("sb2:k:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
        // 其它测试类共享同一个 H2 上下文：清掉本类用到的财报快照，避免 overlay 断言被跨类数据污染
        jdbcTemplate.update("DELETE FROM fundamental_snapshots WHERE secid IN ('1.601318', '116.00700', '1.600036', '1.600037')");
    }

    @Test
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(get(KLINE_PATH))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void seriesIsReturnedWithoutOverlayWhenTheUserHasNoWatchlistRow() throws Exception {
        String token = registerAndLogin();
        when(aiEngineClient.kline(any())).thenReturn(seriesPayload("A_SHARE", "1.601318", "CNY"));

        mockMvc.perform(get(KLINE_PATH).param("range", "1y").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.status").value("OK"))
                .andExpect(jsonPath("$.data.range").value("1y"))
                .andExpect(jsonPath("$.data.points.length()").value(2))
                .andExpect(jsonPath("$.data.points[0].date").value("2026-12-02"))
                .andExpect(jsonPath("$.data.points[0].close").value("55.03"))
                .andExpect(jsonPath("$.data.points[1].changePct").value(nullValue()))
                .andExpect(jsonPath("$.data.overlay").value(nullValue()));
    }

    @Test
    void overlayCarriesOnlyTheCallersEnabledTiersAndAiBand() throws Exception {
        String token = registerAndLogin();
        createStock(token, "中国平安", "A_SHARE", "1.601318", 4, 3);
        when(aiEngineClient.kline(any())).thenReturn(seriesPayload("A_SHARE", "1.601318", "CNY"));

        mockMvc.perform(get(KLINE_PATH).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.overlay.stockId").isNumber())
                .andExpect(jsonPath("$.data.overlay.buyLevelsCount").value(4))
                .andExpect(jsonPath("$.data.overlay.buyLevels.length()").value(4))
                .andExpect(jsonPath("$.data.overlay.buyLevels[0].tier").value(1))
                .andExpect(jsonPath("$.data.overlay.buyLevels[0].price").value("55.000"))
                .andExpect(jsonPath("$.data.overlay.sellLevels.length()").value(3))
                .andExpect(jsonPath("$.data.overlay.sellLevels[2].price").value("78.000"))
                // dormant tier 5 must not be drawn even though a price is stored
                .andExpect(jsonPath("$.data.overlay.buyLevels[4]").doesNotExist());
    }

    @Test
    void overlayCarriesReportPeriodsFromLocalSnapshotsSoTheChartCanMarkFinancials() throws Exception {
        String token = registerAndLogin();
        insertSnapshot("1.600036", "2025-03-31", "Q1");
        insertSnapshot("1.600036", "2025-06-30", "H1");
        // 同一 secid 的其它报告期不得串入；相邻标的也不得混入
        insertSnapshot("1.600036", "2024-12-31", "ANNUAL");
        insertSnapshot("1.600037", "2025-06-30", "H1");
        when(aiEngineClient.kline(any())).thenReturn(seriesPayload("A_SHARE", "1.600036", "CNY"));

        mockMvc.perform(get("/api/v2/quotes/A_SHARE/1.600036/kline").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.overlay.stockId").value(nullValue()))
                .andExpect(jsonPath("$.data.overlay.buyLevels.length()").value(0))
                .andExpect(jsonPath("$.data.overlay.reportDates.length()").value(3))
                .andExpect(jsonPath("$.data.overlay.reportDates[0]").value("2025-06-30"))
                .andExpect(jsonPath("$.data.overlay.reportDates[1]").value("2025-03-31"))
                .andExpect(jsonPath("$.data.overlay.reportDates[2]").value("2024-12-31"));
    }

    @Test
    void publicCacheHoldsNoUserLadderSoTwoUsersNeverShareTiers() throws Exception {
        String userA = registerAndLogin();
        String userB = registerAndLogin();
        createStock(userA, "中国平安", "A_SHARE", "1.601318", 4, 3);
        createStock(userB, "中国平安", "A_SHARE", "1.601318", 2, 2);
        when(aiEngineClient.kline(any())).thenReturn(seriesPayload("A_SHARE", "1.601318", "CNY"));

        MvcResult a = mockMvc.perform(get(KLINE_PATH).header("Authorization", "Bearer " + userA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.overlay.buyLevels.length()").value(4))
                .andReturn();
        MvcResult b = mockMvc.perform(get(KLINE_PATH).header("Authorization", "Bearer " + userB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.overlay.buyLevels.length()").value(2))
                .andExpect(jsonPath("$.data.overlay.sellLevels.length()").value(2))
                .andReturn();

        JsonNode bodyA = objectMapper.readTree(a.getResponse().getContentAsString());
        JsonNode bodyB = objectMapper.readTree(b.getResponse().getContentAsString());
        assertThat(bodyA.path("data").path("points").size()).isEqualTo(2);
        assertThat(bodyB.path("data").path("points").size()).isEqualTo(2);
        assertThat(bodyB.path("data").path("overlay").path("buyLevels").get(0).path("price").asText())
                .isEqualTo("50.000");

        String cached = redisTemplate.opsForValue().get("sb2:k:A_SHARE:1.601318:1y");
        assertThat(cached).isNotNull();
        assertThat(cached).contains("55.03");
        // neither user's private tiers may ever enter the shared cache entry
        assertThat(cached).doesNotContain("55.000").doesNotContain("68.000").doesNotContain("50.000");
        assertThat(cached).doesNotContain("buyLevels").doesNotContain("sellLevels").doesNotContain("overlay");
    }

    @Test
    void cachedSeriesIsReusedAcrossRequests() throws Exception {
        String token = registerAndLogin();
        when(aiEngineClient.kline(any())).thenReturn(seriesPayload("A_SHARE", "1.601318", "CNY"));

        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get(KLINE_PATH).header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.points.length()").value(2));
        }
        verify(aiEngineClient, times(1)).kline(any());
    }

    @Test
    void invalidRangeIsRejectedWith400() throws Exception {
        String token = registerAndLogin();
        mockMvc.perform(get(KLINE_PATH).param("range", "2y").header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void malformedMarketOrSecidIsRejectedWith400() throws Exception {
        String token = registerAndLogin();
        mockMvc.perform(get("/api/v2/quotes/A_SHARE/116.00700/kline")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void upstreamOutageDegradesToDownWithoutBars() throws Exception {
        String token = registerAndLogin();
        when(aiEngineClient.kline(any()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "all sources down"));

        mockMvc.perform(get(KLINE_PATH).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DOWN"))
                .andExpect(jsonPath("$.data.points.length()").value(0))
                .andExpect(jsonPath("$.data.source").value(nullValue()));

        // a failed series is never cached, so recovery is immediate
        assertThat(redisTemplate.opsForValue().get("sb2:k:A_SHARE:1.601318:1y")).isNull();
    }

    @Test
    void aShareAndHkSeriesStayIndependent() throws Exception {
        String token = registerAndLogin();
        when(aiEngineClient.kline(any())).thenReturn(seriesPayload("HK_STOCK", "116.00700", "HKD"));

        mockMvc.perform(get("/api/v2/quotes/HK_STOCK/116.00700/kline")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.market").value("HK_STOCK"))
                .andExpect(jsonPath("$.data.currency").value("HKD"));

        assertThat(redisTemplate.opsForValue().get("sb2:k:HK_STOCK:116.00700:1y")).isNotNull();
        assertThat(redisTemplate.opsForValue().get("sb2:k:A_SHARE:116.00700:1y")).isNull();
    }

    private static Map<String, Object> seriesPayload(String market, String secid, String currency) {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("date", "2026-12-02");
        first.put("open", "54.10");
        first.put("high", "55.40");
        first.put("low", "53.90");
        first.put("close", "55.03");
        first.put("volume", "1234567");
        first.put("amount", "6789012345.00");
        first.put("changePct", "1.72");

        Map<String, Object> second = new LinkedHashMap<>();
        second.put("date", "2026-12-03");
        second.put("open", "55.10");
        second.put("high", "55.90");
        second.put("low", "54.80");
        second.put("close", "55.60");
        second.put("volume", "1000000");
        second.put("amount", "5500000000.00");
        second.put("changePct", null);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("market", market);
        payload.put("secid", secid);
        payload.put("currency", currency);
        payload.put("range", "1y");
        payload.put("source", "EASTMONEY");
        payload.put("asOf", "2026-12-04T10:15:00+08:00");
        payload.put("points", List.of(first, second));
        payload.put("error", null);
        return payload;
    }

    private void insertSnapshot(String secid, String reportDate, String reportType) {
        jdbcTemplate.update("""
                        INSERT INTO fundamental_snapshots
                            (market, secid, report_date, report_type, currency, source, fetched_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """,
                "A_SHARE", secid, java.sql.Date.valueOf(reportDate), reportType, "CNY",
                "EASTMONEY", Timestamp.valueOf("2026-01-01 00:00:00"));
    }

    private String registerAndLogin() throws Exception {
        String username = "kl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("token").asText();
    }

    private void createStock(String token, String name, String market, String secid,
                            int buyCount, int sellCount) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("market", market);
        payload.put("secid", secid);
        payload.put("groupName", "核心");
        payload.put("buyLevelsCount", buyCount);
        payload.put("sellLevelsCount", sellCount);
        payload.put("buyPrice1", "55.00");
        payload.put("buyPrice2", "52.00");
        payload.put("buyPrice3", "49.00");
        payload.put("buyPrice4", "45.00");
        payload.put("buyPrice5", "40.00");
        payload.put("sellPrice1", "68.00");
        payload.put("sellPrice2", "72.00");
        payload.put("sellPrice3", "78.00");
        if (buyCount == 2) {
            payload.put("buyPrice1", "50.00");
            payload.put("buyPrice2", "48.00");
            payload.put("sellPrice1", "70.00");
            payload.put("sellPrice2", "75.00");
        }
        mockMvc.perform(post("/api/v2/stocks")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk());
    }
}
