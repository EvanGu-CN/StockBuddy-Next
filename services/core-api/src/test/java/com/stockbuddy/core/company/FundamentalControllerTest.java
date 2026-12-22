package com.stockbuddy.core.company;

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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
class FundamentalControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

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
    void resetUpstream() {
        reset(aiEngineClient);
        jdbcTemplate.update("DELETE FROM fundamental_snapshots");
    }

    @Test
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(get("/api/v2/stocks/1/fundamentals"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void anotherUsersStockIsNotFound() throws Exception {
        String owner = registerAndLogin();
        String other = registerAndLogin();
        long stockId = createStock(owner, "中国平安", "A_SHARE", "1.601318");

        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/fundamentals")
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void firstReadFetchesPersistsAndReturnsFourLineSummary() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "中国平安", "A_SHARE", "1.601318");
        when(aiEngineClient.fundamentals(any())).thenReturn(payload(
                period("2026-09-30", "Q3", "728134000000", "96645000000", "9.4", "5.55", "57.674", "-12.58", "-27.25"),
                period("2026-06-30", "H1", "575138000000", "92585000000", "9.0", "5.30", "56.78", "15.01", "36.06")));

        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/fundamentals")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.market").value("A_SHARE"))
                .andExpect(jsonPath("$.data.currency").value("CNY"))
                .andExpect(jsonPath("$.data.status").value("OK"))
                .andExpect(jsonPath("$.data.stale").value(false))
                .andExpect(jsonPath("$.data.latest.reportDate").value("2026-09-30"))
                .andExpect(jsonPath("$.data.latest.reportType").value("Q3"))
                .andExpect(jsonPath("$.data.latest.revenue").value("728134000000.0000"))
                .andExpect(jsonPath("$.data.latest.netProfit").value("96645000000.0000"))
                .andExpect(jsonPath("$.data.latest.roe").value("9.4000"))
                .andExpect(jsonPath("$.data.summary.length()").value(4))
                .andExpect(jsonPath("$.data.summary[0].key").value("revenue"))
                .andExpect(jsonPath("$.data.summary[0].label").value("营业收入"))
                .andExpect(jsonPath("$.data.summary[0].yoy").value("-12.5800"))
                .andExpect(jsonPath("$.data.summary[3].key").value("eps"))
                .andExpect(jsonPath("$.data.periods.length()").value(2))
                .andExpect(jsonPath("$.data.financeReview.reportDate").value("2026-09-30"));

        assertThat(snapshotCount()).isEqualTo(2);
    }

    @Test
    void refreshIsIdempotentAndRepeatedReadsHitTheCache() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "中国平安", "A_SHARE", "1.601318");
        when(aiEngineClient.fundamentals(any())).thenReturn(payload(
                period("2026-09-30", "Q3", "728134000000", "96645000000", "9.4", "5.55", "57.674", "-12.58", "-27.25")));

        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/fundamentals")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.periods.length()").value(1));
        // within the 24h TTL the persisted snapshot is served without touching upstream
        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/fundamentals")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.periods.length()").value(1));
        verify(aiEngineClient, times(1)).fundamentals(any());

        // an explicit refresh re-reads upstream but must not duplicate the period
        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/fundamentals")
                        .param("refresh", "true")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.periods.length()").value(1));
        verify(aiEngineClient, times(2)).fundamentals(any());
        assertThat(snapshotCount()).isEqualTo(1);
    }

    @Test
    void aShareAndHkSnapshotsKeepTheirOwnCurrencyAndIdentity() throws Exception {
        String token = registerAndLogin();
        long aStock = createStock(token, "中国平安", "A_SHARE", "1.601318");
        long hStock = createStock(token, "中国平安", "HK_STOCK", "116.02318");

        when(aiEngineClient.fundamentals(any())).thenReturn(payload(
                period("2026-09-30", "Q3", "728134000000", "96645000000", "9.4", "5.55", "57.674", "-12.58", "-27.25")));
        mockMvc.perform(get("/api/v2/stocks/" + aStock + "/fundamentals")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currency").value("CNY"))
                .andExpect(jsonPath("$.data.latest.currency").value("CNY"));

        when(aiEngineClient.fundamentals(any())).thenReturn(payload(
                period("2026-09-30", "Q3", "HKD", "608579000000", "177727000000", "15.03", "19.697", null, "9.18", "6.69")));
        mockMvc.perform(get("/api/v2/stocks/" + hStock + "/fundamentals")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currency").value("HKD"))
                .andExpect(jsonPath("$.data.latest.currency").value("HKD"))
                .andExpect(jsonPath("$.data.latest.bvps").value(nullValue()));

        assertThat(snapshotCount("A_SHARE", "1.601318")).isEqualTo(1);
        assertThat(snapshotCount("HK_STOCK", "116.02318")).isEqualTo(1);
    }

    @Test
    void hkStockPreservesTradingCurrencyWhileKeepingReportCurrencyFromPeriod() throws Exception {
        String token = registerAndLogin();
        long hStock = createStock(token, "腾讯控股", "HK_STOCK", "116.00700");

        when(aiEngineClient.fundamentals(any())).thenReturn(payload(
                period("2026-09-30", "Q3", "CNY", "608579000000", "177727000000", "15.03", "19.697", null, "9.18", "6.69")));
        mockMvc.perform(get("/api/v2/stocks/" + hStock + "/fundamentals")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currency").value("HKD"))
                .andExpect(jsonPath("$.data.latest.currency").value("CNY"))
                .andExpect(jsonPath("$.data.summary[0].unit").value("CNY"))
                .andExpect(jsonPath("$.data.summary[1].unit").value("CNY"))
                .andExpect(jsonPath("$.data.summary[3].unit").value("CNY"));
    }

    @Test
    void missingMetricsAreNeverFilledWithZero() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "中国平安", "A_SHARE", "1.601318");
        when(aiEngineClient.fundamentals(any())).thenReturn(payload(
                period("2026-09-30", "Q3", "728134000000", null, null, null, null, null, null)));

        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/fundamentals")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.latest.netProfit").value(nullValue()))
                .andExpect(jsonPath("$.data.latest.roe").value(nullValue()))
                .andExpect(jsonPath("$.data.latest.eps").value(nullValue()))
                .andExpect(jsonPath("$.data.latest.revenueYoy").value(nullValue()))
                .andExpect(jsonPath("$.data.summary[1].value").value(nullValue()))
                .andExpect(jsonPath("$.data.summary[0].value").value("728134000000.0000"));
    }

    @Test
    void upstreamOutageWithoutSnapshotDegradesToDown() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "中国平安", "A_SHARE", "1.601318");
        when(aiEngineClient.fundamentals(any()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "f10 down"));

        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/fundamentals")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DOWN"))
                .andExpect(jsonPath("$.data.periods.length()").value(0))
                .andExpect(jsonPath("$.data.latest").value(nullValue()))
                .andExpect(jsonPath("$.data.financeReview.needed").value(false));
    }

    @Test
    void upstreamOutageWithSnapshotServesStaleData() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "中国平安", "A_SHARE", "1.601318");
        when(aiEngineClient.fundamentals(any())).thenReturn(payload(
                period("2026-09-30", "Q3", "728134000000", "96645000000", "9.4", "5.55", "57.674", "-12.58", "-27.25")));
        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/fundamentals")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.status").value("OK"));

        when(aiEngineClient.fundamentals(any()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "f10 down"));
        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/fundamentals")
                        .param("refresh", "true")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("OK"))
                .andExpect(jsonPath("$.data.stale").value(true))
                .andExpect(jsonPath("$.data.latest.revenue").value("728134000000.0000"));
    }

    private static Map<String, Object> period(String reportDate, String reportType, String revenue,
                                              String netProfit, String roe, String eps, String bvps,
                                              String revenueYoy, String profitYoy) {
        return period(reportDate, reportType, "CNY", revenue, netProfit, roe, eps, bvps, revenueYoy, profitYoy);
    }

    private static Map<String, Object> period(String reportDate, String reportType, String currency, String revenue,
                                              String netProfit, String roe, String eps, String bvps,
                                              String revenueYoy, String profitYoy) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("reportDate", reportDate);
        row.put("reportType", reportType);
        row.put("currency", currency);
        row.put("revenue", revenue);
        row.put("netProfit", netProfit);
        row.put("roe", roe);
        row.put("eps", eps);
        row.put("bvps", bvps);
        row.put("revenueYoy", revenueYoy);
        row.put("profitYoy", profitYoy);
        return row;
    }

    @SafeVarargs
    private static Map<String, Object> payload(Map<String, Object>... items) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", "EASTMONEY");
        // pinned to "now" so the 24h freshness window never depends on the wall clock
        payload.put("fetchedAt", OffsetDateTime.now(ZoneId.of("Asia/Shanghai")).toString());
        payload.put("items", new ArrayList<>(List.of(items)));
        return payload;
    }

    private int snapshotCount() {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM fundamental_snapshots", Integer.class);
        return count == null ? 0 : count;
    }

    private int snapshotCount(String market, String secid) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM fundamental_snapshots WHERE market = ? AND secid = ?",
                Integer.class, market, secid);
        return count == null ? 0 : count;
    }

    private String registerAndLogin() throws Exception {
        String username = "fd_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("token").asText();
    }

    private long createStock(String token, String name, String market, String secid) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("market", market);
        payload.put("secid", secid);
        payload.put("groupName", "核心");
        payload.put("buyLevelsCount", 2);
        payload.put("sellLevelsCount", 2);
        payload.put("buyPrice1", "55.00");
        payload.put("buyPrice2", "52.00");
        payload.put("sellPrice1", "68.00");
        payload.put("sellPrice2", "72.00");
        MvcResult result = mockMvc.perform(post("/api/v2/stocks")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        return body.path("data").path("id").asLong();
    }
}
