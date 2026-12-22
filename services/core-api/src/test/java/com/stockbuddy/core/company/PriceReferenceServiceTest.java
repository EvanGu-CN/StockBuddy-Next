package com.stockbuddy.core.company;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.domain.entity.FundamentalSnapshot;
import com.stockbuddy.core.domain.entity.ValuationSnapshot;
import com.stockbuddy.core.domain.mapper.AiValuationMapper;
import com.stockbuddy.core.domain.mapper.FundamentalSnapshotMapper;
import com.stockbuddy.core.domain.mapper.ValuationSnapshotMapper;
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

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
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

/**
 * Three independent price-reference blocks, the 3-day gap gate and A/H isolation.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PriceReferenceServiceTest {

    private static final String REPORT_DATE = "2026-09-30";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private FundamentalSnapshotMapper fundamentalMapper;

    @Autowired
    private AiValuationMapper valuationMapper;

    @Autowired
    private ValuationSnapshotMapper historyMapper;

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
        jdbcTemplate.update("DELETE FROM fundamental_snapshots");
        jdbcTemplate.update("DELETE FROM valuation_snapshots");
        jdbcTemplate.update("DELETE FROM ai_valuations");
        Set<String> keys = redisTemplate.keys("sb2:q:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    @Test
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(get("/api/v2/stocks/1/price-references"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void topLevelArrayScenariosPopulateBandInPriceReferences() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "A_SHARE", "1.601318");
        seedValuation(token, "A_SHARE", "1.601318", "60.000",
                "[{\"name\":\"bear\",\"value\":45},{\"name\":\"base\",\"value\":60},{\"name\":\"bull\",\"value\":75}]");
        stubQuote("A_SHARE", "1.601318", "58.32", "10.00", "1.50", "2026-10-02T10:00:00+08:00");

        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/price-references")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valuation.low").value("45"))
                .andExpect(jsonPath("$.data.valuation.mid").value("60"))
                .andExpect(jsonPath("$.data.valuation.high").value("75"));
    }

    @Test
    void anotherUsersStockIsNotFound() throws Exception {
        String owner = registerAndLogin();
        String other = registerAndLogin();
        long stockId = createStock(owner, "A_SHARE", "1.601318");

        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/price-references")
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void threeBlocksAreComputedIndependentlyWithinTheGapWindow() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "A_SHARE", "1.601318");
        seedReport("A_SHARE", "1.601318", "5.55", "57.674", "CNY");
        seedValuation(token, "A_SHARE", "1.601318", "60.000");
        seedHistory("A_SHARE", "1.601318", 100);
        stubQuote("A_SHARE", "1.601318", "58.32", "10.00", "1.50", "2026-10-02T10:00:00+08:00");

        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/price-references")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currency").value("CNY"))
                .andExpect(jsonPath("$.data.reportDate").value(REPORT_DATE))
                // 估值块: scenario band + ladder + position
                .andExpect(jsonPath("$.data.valuation.status").value("ok"))
                .andExpect(jsonPath("$.data.valuation.weightedValue").value("60.000"))
                .andExpect(jsonPath("$.data.valuation.low").value("40"))
                .andExpect(jsonPath("$.data.valuation.mid").value("60"))
                .andExpect(jsonPath("$.data.valuation.high").value("80"))
                .andExpect(jsonPath("$.data.valuation.referenceBuy.length()").value(5))
                .andExpect(jsonPath("$.data.valuation.referenceSell.length()").value(5))
                // 58.32 sits inside the 3%-step ladder band -> waiting
                .andExpect(jsonPath("$.data.valuation.pricePosition").value("waiting"))
                // PE block: 2 calendar days from the report -> allowed
                .andExpect(jsonPath("$.data.pe.status").value("ok"))
                .andExpect(jsonPath("$.data.pe.current").value("10.00"))
                .andExpect(jsonPath("$.data.pe.sampleSize").value(100))
                .andExpect(jsonPath("$.data.pe.multiple").isString())
                .andExpect(jsonPath("$.data.pe.impliedPrice").isString())
                .andExpect(jsonPath("$.data.pb.status").value("ok"))
                .andExpect(jsonPath("$.data.pb.current").value("1.50"));
    }

    @Test
    void gapBeyondThreeDaysInvalidatesPeAndPbButKeepsTheValuationBlock() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "A_SHARE", "1.601318");
        seedReport("A_SHARE", "1.601318", "5.55", "57.674", "CNY");
        seedValuation(token, "A_SHARE", "1.601318", "60.000");
        seedHistory("A_SHARE", "1.601318", 100);
        stubQuote("A_SHARE", "1.601318", "58.32", "10.00", "1.50", "2026-10-06T10:00:00+08:00");

        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/price-references")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valuation.status").value("ok"))
                .andExpect(jsonPath("$.data.pe.status").value("invalid"))
                .andExpect(jsonPath("$.data.pe.reason", containsString("超过 3 天")))
                .andExpect(jsonPath("$.data.pe.impliedPrice").value(nullValue()))
                .andExpect(jsonPath("$.data.pb.status").value("invalid"))
                .andExpect(jsonPath("$.data.pb.impliedPrice").value(nullValue()));
    }

    @Test
    void missingHistoryDegradesOnlyTheMultipleBlocks() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "A_SHARE", "1.601318");
        seedReport("A_SHARE", "1.601318", "5.55", "57.674", "CNY");
        seedValuation(token, "A_SHARE", "1.601318", "60.000");
        // upstream has no series for this entity
        when(aiEngineClient.valuationHistory(any())).thenReturn(Map.of("items", List.of()));
        stubQuote("A_SHARE", "1.601318", "58.32", "10.00", "1.50", "2026-10-02T10:00:00+08:00");

        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/price-references")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valuation.status").value("ok"))
                .andExpect(jsonPath("$.data.pe.status").value("missing"))
                .andExpect(jsonPath("$.data.pe.reason", containsString("缺少历史 PE_TTM 序列")))
                .andExpect(jsonPath("$.data.pb.status").value("missing"));
    }

    @Test
    void missingValuationDegradesOnlyTheValuationBlock() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "A_SHARE", "1.601318");
        seedReport("A_SHARE", "1.601318", "5.55", "57.674", "CNY");
        seedHistory("A_SHARE", "1.601318", 100);
        stubQuote("A_SHARE", "1.601318", "58.32", "10.00", "1.50", "2026-10-02T10:00:00+08:00");

        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/price-references")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valuation.status").value("missing"))
                .andExpect(jsonPath("$.data.valuation.reason", containsString("暂无 AI 估值")))
                .andExpect(jsonPath("$.data.pe.status").value("ok"))
                .andExpect(jsonPath("$.data.pb.status").value("ok"));
    }

    @Test
    void invalidScenarioStructureIsRejectedInsteadOfGuessed() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "A_SHARE", "1.601318");
        seedReport("A_SHARE", "1.601318", "5.55", "57.674", "CNY");
        seedValuation(token, "A_SHARE", "1.601318", "60.000", "{\"scenarios\":[{\"name\":\"base\",\"value\":60}]}");
        stubQuote("A_SHARE", "1.601318", "58.32", "10.00", "1.50", "2026-10-02T10:00:00+08:00");

        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/price-references")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valuation.status").value("invalid"))
                .andExpect(jsonPath("$.data.valuation.reason", containsString("三情景")));
    }

    @Test
    void hkStockUsesItsOwnCurrencyAndNeverBorrowsTheAShareSeries() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "HK_STOCK", "116.02318");
        seedReport("HK_STOCK", "116.02318", "19.697", null, "HKD");
        seedValuation(token, "HK_STOCK", "116.02318", "70.000");
        seedHistory("A_SHARE", "1.601318", 100); // an A-share series that must not be used
        stubQuote("HK_STOCK", "116.02318", "65.00", "12.50", "2.10", "2026-10-02T10:00:00+08:00");

        mockMvc.perform(get("/api/v2/stocks/" + stockId + "/price-references")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currency").value("HKD"))
                .andExpect(jsonPath("$.data.valuation.currency").value("HKD"))
                .andExpect(jsonPath("$.data.pe.status").value("missing"))
                .andExpect(jsonPath("$.data.pe.reason", containsString("缺少历史 PE_TTM 序列")))
                .andExpect(jsonPath("$.data.notes[3]", containsString("不引用 A 股倍数")));
    }

    @Test
    void referenceSeriesIsReusedAcrossReads() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "A_SHARE", "1.601318");
        seedReport("A_SHARE", "1.601318", "5.55", "57.674", "CNY");
        seedHistory("A_SHARE", "1.601318", 100);
        stubQuote("A_SHARE", "1.601318", "58.32", "10.00", "1.50", "2026-10-02T10:00:00+08:00");

        for (int i = 0; i < 2; i++) {
            mockMvc.perform(get("/api/v2/stocks/" + stockId + "/price-references")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk());
        }
        verify(aiEngineClient, times(0)).valuationHistory(any());
    }

    private void stubQuote(String market, String secid, String last, String pe, String pb, String asOf) {
        when(aiEngineClient.batchQuotes(any())).thenReturn(batch(snapshot(market, secid, last, pe, pb, asOf)));
    }

    private void seedReport(String market, String secid, String eps, String bvps, String currency) {
        FundamentalSnapshot row = new FundamentalSnapshot();
        row.setMarket(market);
        row.setSecid(secid);
        row.setReportDate(LocalDate.parse(REPORT_DATE));
        row.setReportType("Q3");
        row.setCurrency(currency);
        row.setRevenue(new BigDecimal("728134000000"));
        row.setNetProfit(new BigDecimal("96645000000"));
        row.setRoe(new BigDecimal("9.4000"));
        row.setEps(eps == null ? null : new BigDecimal(eps));
        row.setBvps(bvps == null ? null : new BigDecimal(bvps));
        row.setSource("EASTMONEY");
        row.setFetchedAt(LocalDateTime.now());
        fundamentalMapper.insert(row);
    }

    private void seedValuation(String token, String market, String secid, String weighted) throws Exception {
        seedValuation(token, market, secid, weighted,
                "{\"scenarios\":[{\"name\":\"bear\",\"value\":40},{\"name\":\"base\",\"value\":60},{\"name\":\"bull\",\"value\":80}]}");
    }

    private void seedValuation(String token, String market, String secid, String weighted,
                               String scenariosJson) throws Exception {
        Long userId = currentUserId(token);
        AiValuation valuation = new AiValuation();
        valuation.setUserId(userId);
        valuation.setBatchId("batch-" + UUID.randomUUID().toString().substring(0, 8));
        valuation.setMarket(market);
        valuation.setSecid(secid);
        valuation.setStockName("示例");
        valuation.setCurrency("A_SHARE".equals(market) ? "CNY" : "HKD");
        valuation.setEngineVersion("test-engine");
        // keep the valuation inside the 90-day ladder freshness window no matter when the suite runs
        valuation.setDataAsOf(LocalDate.now().minusDays(5));
        valuation.setWeightedValue(new BigDecimal(weighted));
        valuation.setUncertainty("MEDIUM");
        valuation.setScenariosJson(scenariosJson);
        valuation.setFullReportMd("# report");
        valuation.setSanitizedHtml("<p>report</p>");
        valuation.setStructureStatus("OK");
        valuation.setCreatedAt(LocalDateTime.now());
        valuationMapper.insert(valuation);
    }

    private void seedHistory(String market, String secid, int count) {
        LocalDate start = LocalDate.parse("2026-09-29");
        LocalDateTime now = LocalDateTime.now();
        for (int i = 0; i < count; i++) {
            ValuationSnapshot row = new ValuationSnapshot();
            row.setMarket(market);
            row.setSecid(secid);
            row.setTradeDate(start.minusDays(i));
            row.setPeTtm(new BigDecimal("8.00").add(new BigDecimal("0.05").multiply(BigDecimal.valueOf(i))));
            row.setPb(new BigDecimal("1.00").add(new BigDecimal("0.005").multiply(BigDecimal.valueOf(i))));
            row.setSource("EASTMONEY");
            row.setCreatedAt(now);
            historyMapper.insert(row);
        }
    }

    private Long currentUserId(String token) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v2/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        return body.path("data").path("id").asLong();
    }

    private static Map<String, Object> snapshot(String market, String secid, String last,
                                                String pe, String pb, String asOf) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("market", market);
        map.put("secid", secid);
        map.put("currency", "A_SHARE".equals(market) ? "CNY" : "HKD");
        map.put("name", "示例");
        map.put("last", last);
        map.put("prevClose", "54.36");
        map.put("change", "0.67");
        map.put("changePct", "1.23");
        map.put("open", "54.50");
        map.put("high", "55.80");
        map.put("low", "54.10");
        map.put("pe", pe);
        map.put("pb", pb);
        map.put("marketCap", "1050000000000");
        map.put("floatMarketCap", null);
        map.put("dividendYield", "3.00");
        map.put("turnoverRate", "0.42");
        map.put("source", "TENCENT");
        map.put("asOf", asOf);
        map.put("stale", false);
        map.put("error", null);
        return map;
    }

    @SafeVarargs
    private static Map<String, Object> batch(Map<String, Object>... items) {
        return Map.of("items", List.of(items), "sourceHealth", "OK", "asOf", "2026-10-02T10:00:00+08:00");
    }

    private String registerAndLogin() throws Exception {
        String username = "pr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("token").asText();
    }

    private long createStock(String token, String market, String secid) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "示例公司");
        payload.put("market", market);
        payload.put("secid", secid);
        payload.put("groupName", "核心");
        payload.put("buyLevelsCount", 4);
        payload.put("sellLevelsCount", 3);
        payload.put("buyPrice1", "55.00");
        payload.put("buyPrice2", "52.00");
        payload.put("buyPrice3", "49.00");
        payload.put("buyPrice4", "45.00");
        payload.put("sellPrice1", "68.00");
        payload.put("sellPrice2", "72.00");
        payload.put("sellPrice3", "78.00");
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
