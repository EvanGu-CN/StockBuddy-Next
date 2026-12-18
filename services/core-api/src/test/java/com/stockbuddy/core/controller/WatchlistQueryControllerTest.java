package com.stockbuddy.core.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.domain.mapper.AiValuationMapper;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F-06: opt-in watchlist columns, server-side decision ordering, filters and the
 * backward-compatible no-include path.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WatchlistQueryControllerTest {

    private static final AtomicInteger SECID_SEQ = new AtomicInteger(700000);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AiValuationMapper valuationMapper;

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
    }

    @Test
    void withoutIncludeTheResponseStaysLegacyAndNeverCallsUpstream() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, aSecid(), "中国平安", "55.00", "52.00", "68.00", "72.00");

        mockMvc.perform(get("/api/v2/stocks").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(stockId))
                .andExpect(jsonPath("$.data[0].buyPrice1").value(55.00))
                .andExpect(jsonPath("$.data[0].quote").value(nullValue()))
                .andExpect(jsonPath("$.data[0].decision").value(nullValue()))
                .andExpect(jsonPath("$.data[0].tradingSpace").value(nullValue()))
                .andExpect(jsonPath("$.data[0].latestValuation").value(nullValue()));

        verify(aiEngineClient, never()).batchQuotes(any());
    }

    @Test
    void includeQuoteAndDecisionComputesServerSideColumns() throws Exception {
        stubQuotes("54.80", "1.23");
        String token = registerAndLogin();
        createStock(token, aSecid(), "中国平安", "55.00", "52.00", "68.00", "72.00");

        mockMvc.perform(get("/api/v2/stocks?include=quote,decision")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].quote.last").value("54.80"))
                .andExpect(jsonPath("$.data[0].quote.changePct").value("1.23"))
                .andExpect(jsonPath("$.data[0].quote.stale").value(false))
                .andExpect(jsonPath("$.data[0].decision.zone").value("BUY_TRIGGERED"))
                .andExpect(jsonPath("$.data[0].decision.tier").value(1))
                .andExpect(jsonPath("$.data[0].decision.nextType").value("buy"))
                .andExpect(jsonPath("$.data[0].decision.nextTier").value(2))
                .andExpect(jsonPath("$.data[0].decision.nextPrice").value(52.00))
                .andExpect(jsonPath("$.data[0].tradingSpace.value").value(23.64))
                .andExpect(jsonPath("$.data[0].tradingSpace.tone").value("normal"))
                .andExpect(jsonPath("$.data[0].financeReview.needed").value(false));
    }

    @Test
    void includeAiAddsLatestValuationAndGap() throws Exception {
        stubQuotes("55.03", "1.23");
        String token = registerAndLogin();
        String secid = aSecid();
        long stockId = createStock(token, secid, "中国平安", "55.00", "52.00", "68.00", "72.00");
        long userId = userIdOf(token);
        insertValuation(userId, stockId, "A_SHARE", secid, "60.000");

        mockMvc.perform(get("/api/v2/stocks?include=ai")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].latestValuation.weightedValue").value(60.000))
                .andExpect(jsonPath("$.data[0].latestValuation.currency").value("CNY"))
                .andExpect(jsonPath("$.data[0].aiGapPct").value(-8.28))
                // include=ai alone does not compute the full decision column
                .andExpect(jsonPath("$.data[0].decision").value(nullValue()));
    }

    @Test
    void sortDecisionPutsTriggeredBuyBeforeWaitingRows() throws Exception {
        stubQuotes("55.03", "1.23");
        String token = registerAndLogin();
        long waiting = createStock(token, aSecid(), "等待标的", "50.00", "48.00", "70.00", "75.00");
        long triggered = createStock(token, aSecid(), "触发标的", "60.00", "58.00", "70.00", "75.00");

        mockMvc.perform(get("/api/v2/stocks?include=decision&sort=decision")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value(triggered))
                .andExpect(jsonPath("$.data[0].decision.zone").value("BUY_TRIGGERED"))
                .andExpect(jsonPath("$.data[1].id").value(waiting))
                .andExpect(jsonPath("$.data[1].decision.zone").value("WAITING"));
    }

    @Test
    void groupTagAndKeywordFiltersAreApplied() throws Exception {
        stubQuotes("55.03", "1.23");
        String token = registerAndLogin();
        long core = createStock(token, aSecid(), "中国平安", "55.00", "52.00", "68.00", "72.00");
        long other = createStock(token, aSecid(), "招商银行", "35.00", "33.00", "45.00", "48.00");
        long groupId = createGroup(token, "核心持仓");
        long tagId = createTag(token, "价值");
        addMember(token, groupId, core);
        setTags(token, other, tagId);

        mockMvc.perform(get("/api/v2/stocks?groupId=" + groupId + "&include=decision")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(core));

        mockMvc.perform(get("/api/v2/stocks?tagId=" + tagId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(other));

        mockMvc.perform(get("/api/v2/stocks?q=中国平安")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));

        mockMvc.perform(get("/api/v2/stocks?q=不存在的公司")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void unknownIncludeOrSortIsRejectedWith400() throws Exception {
        String token = registerAndLogin();
        mockMvc.perform(get("/api/v2/stocks?include=everything")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        mockMvc.perform(get("/api/v2/stocks?sort=random")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void foreignGroupFilterIsNotFound() throws Exception {
        String owner = registerAndLogin();
        String other = registerAndLogin();
        long groupId = createGroup(owner, "别人的分组");
        mockMvc.perform(get("/api/v2/stocks?groupId=" + groupId)
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------ helpers

    @SuppressWarnings("unchecked")
    private void stubQuotes(String last, String changePct) {
        when(aiEngineClient.batchQuotes(any())).thenAnswer(invocation -> {
            Map<String, Object> body = invocation.getArgument(0);
            List<Map<String, String>> items = (List<Map<String, String>>) body.get("items");
            List<Map<String, Object>> snapshots = items.stream().map(item -> {
                Map<String, Object> snapshot = new LinkedHashMap<>();
                snapshot.put("market", item.get("market"));
                snapshot.put("secid", item.get("secid"));
                snapshot.put("currency", "A_SHARE".equals(item.get("market")) ? "CNY" : "HKD");
                snapshot.put("name", "示例");
                snapshot.put("last", last);
                snapshot.put("prevClose", "54.36");
                snapshot.put("change", "0.67");
                snapshot.put("changePct", changePct);
                snapshot.put("source", "TENCENT");
                snapshot.put("asOf", "2026-12-04T10:15:00+08:00");
                snapshot.put("stale", false);
                return snapshot;
            }).toList();
            return Map.of("items", snapshots, "sourceHealth", "OK",
                    "asOf", "2026-12-04T10:15:00+08:00");
        });
    }

    private long createStock(String token, String secid, String name, String b1, String b2,
                             String s1, String s2) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("market", "A_SHARE");
        payload.put("secid", secid);
        payload.put("buyLevelsCount", 2);
        payload.put("sellLevelsCount", 2);
        payload.put("buyPrice1", b1);
        payload.put("buyPrice2", b2);
        payload.put("sellPrice1", s1);
        payload.put("sellPrice2", s2);
        MvcResult result = mockMvc.perform(post("/api/v2/stocks")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asLong();
    }

    private long createGroup(String token, String name) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v2/groups")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", name))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asLong();
    }

    private long createTag(String token, String name) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v2/tags")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", name))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asLong();
    }

    private void addMember(String token, long groupId, long stockId) throws Exception {
        mockMvc.perform(post("/api/v2/groups/" + groupId + "/members")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("stockIds", List.of(stockId)))))
                .andExpect(status().isOk());
    }

    private void setTags(String token, long stockId, long tagId) throws Exception {
        mockMvc.perform(post("/api/v2/stocks/" + stockId + "/tags")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("tagIds", List.of(tagId)))))
                .andExpect(status().isOk());
    }

    private long userIdOf(String token) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v2/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asLong();
    }

    private String secidOf(long stockId) {
        return SECIDS.get(stockId);
    }

    private static final Map<Long, String> SECIDS = new java.util.concurrent.ConcurrentHashMap<>();

    private void insertValuation(long userId, long stockId, String market, String secid,
                                 String weightedValue) {
        AiValuation valuation = new AiValuation();
        valuation.setUserId(userId);
        valuation.setBatchId("b-" + UUID.randomUUID());
        valuation.setWatchlistStockId(stockId);
        valuation.setMarket(market);
        valuation.setSecid(secid);
        valuation.setStockName("中国平安");
        valuation.setCurrency("CNY");
        valuation.setEngineVersion("v2.0.0");
        valuation.setDataAsOf(LocalDate.of(2026, 9, 30));
        valuation.setWeightedValue(new BigDecimal(weightedValue));
        valuation.setUncertainty("MEDIUM");
        valuation.setScenariosJson("[]");
        valuation.setCitationsJson("[]");
        valuation.setFullReportMd("test");
        valuation.setSanitizedHtml("<p>test</p>");
        valuation.setStructureStatus("OK");
        valuationMapper.insert(valuation);
    }

    private String registerAndLogin() throws Exception {
        String username = "f06_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", username, "password", "secret123"))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    private String aSecid() {
        int n = 600000 + Math.abs(SECID_SEQ.incrementAndGet() % 300000);
        return "1." + n;
    }
}
