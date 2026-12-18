package com.stockbuddy.core.company;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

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
 * A/H premium: design-doc formula, FX cache, explicit degradation and entity isolation.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AhPremiumServiceTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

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
        Set<String> fxKeys = redisTemplate.keys("sb2:fx:*");
        if (fxKeys != null && !fxKeys.isEmpty()) {
            redisTemplate.delete(fxKeys);
        }
    }

    @Test
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(get("/api/v2/quotes/A_SHARE/1.601318/ah-premium"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void premiumFollowsTheDesignFormulaAndAppliesDividendTax() throws Exception {
        String token = registerAndLogin();
        stubPairQuotes("55.00", "60.00", "3.00");
        stubFx("0.85");

        mockMvc.perform(get("/api/v2/quotes/A_SHARE/1.601318/ah-premium")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ok"))
                .andExpect(jsonPath("$.data.companyName").value("中国平安"))
                .andExpect(jsonPath("$.data.aSecid").value("1.601318"))
                .andExpect(jsonPath("$.data.hSecid").value("116.02318"))
                .andExpect(jsonPath("$.data.aPrice").value("55.00"))
                .andExpect(jsonPath("$.data.hPrice").value("60.00"))
                .andExpect(jsonPath("$.data.fxRate").value("0.85"))
                // (55 / (60 × 0.85) - 1) × 100 = 7.84
                .andExpect(jsonPath("$.data.premiumPct").value("7.84"))
                // (1 - 51 / 55) × 100 = 7.27
                .andExpect(jsonPath("$.data.discountPct").value("7.27"))
                .andExpect(jsonPath("$.data.dividendYield").value("3.00"))
                .andExpect(jsonPath("$.data.dividendYieldAfterTax").value("2.40"))
                .andExpect(jsonPath("$.data.dividendYieldNote", containsString("20% 股息税")));
    }

    @Test
    void fxRateIsCachedForAnHour() throws Exception {
        String token = registerAndLogin();
        stubPairQuotes("55.00", "60.00", "3.00");
        stubFx("0.85");

        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/v2/quotes/A_SHARE/1.601318/ah-premium")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.fxRate").value("0.85"));
        }
        verify(aiEngineClient, times(1)).fxRate(any());
    }

    @Test
    void hkSidePathResolvesTheSamePairWithoutMergingEntities() throws Exception {
        String token = registerAndLogin();
        stubPairQuotes("55.00", "60.00", "3.00");
        stubFx("0.85");

        mockMvc.perform(get("/api/v2/quotes/HK_STOCK/116.02318/ah-premium")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.market").value("HK_STOCK"))
                .andExpect(jsonPath("$.data.secid").value("116.02318"))
                .andExpect(jsonPath("$.data.aSecid").value("1.601318"))
                .andExpect(jsonPath("$.data.hSecid").value("116.02318"))
                .andExpect(jsonPath("$.data.premiumPct").value("7.84"));
    }

    @Test
    void entityWithoutAPairIsExplicitlyMissing() throws Exception {
        String token = registerAndLogin();
        mockMvc.perform(get("/api/v2/quotes/A_SHARE/1.600519/ah-premium")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("missing"))
                .andExpect(jsonPath("$.data.premiumPct").value(nullValue()))
                .andExpect(jsonPath("$.data.reason", containsString("未收录该标的的 A/H 对照")));
    }

    @Test
    void missingHkPriceNeverProducesAPremium() throws Exception {
        String token = registerAndLogin();
        stubPairQuotes("55.00", null, "3.00");
        stubFx("0.85");

        mockMvc.perform(get("/api/v2/quotes/A_SHARE/1.601318/ah-premium")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("missing"))
                .andExpect(jsonPath("$.data.premiumPct").value(nullValue()))
                .andExpect(jsonPath("$.data.hPrice").value(nullValue()));
    }

    @Test
    void missingFxDegradesToDownInsteadOfGuessing() throws Exception {
        String token = registerAndLogin();
        stubPairQuotes("55.00", "60.00", "3.00");
        when(aiEngineClient.fxRate(any())).thenReturn(Map.of("rate", "", "error", "fx_unavailable"));

        mockMvc.perform(get("/api/v2/quotes/A_SHARE/1.601318/ah-premium")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("down"))
                .andExpect(jsonPath("$.data.premiumPct").value(nullValue()))
                .andExpect(jsonPath("$.data.reason", containsString("汇率暂不可用")));
    }

    private void stubPairQuotes(String aPrice, String hPrice, String dividendYield) {
        when(aiEngineClient.batchQuotes(any())).thenReturn(Map.of(
                "items", List.of(
                        snapshot("A_SHARE", "1.601318", aPrice, "CNY", dividendYield),
                        snapshot("HK_STOCK", "116.02318", hPrice, "HKD", dividendYield)),
                "sourceHealth", "OK",
                "asOf", "2026-12-04T10:15:00+08:00"));
    }

    private void stubFx(String rate) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("base", "HKD");
        payload.put("quote", "CNY");
        payload.put("rate", rate);
        payload.put("asOf", "2026-12-04T11:30:00+08:00");
        payload.put("source", "SINA");
        payload.put("error", null);
        when(aiEngineClient.fxRate(any())).thenReturn(payload);
    }

    private static Map<String, Object> snapshot(String market, String secid, String last,
                                                String currency, String dividendYield) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("market", market);
        map.put("secid", secid);
        map.put("currency", currency);
        map.put("name", "中国平安");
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
        map.put("dividendYield", dividendYield);
        map.put("turnoverRate", "0.42");
        map.put("source", "TENCENT");
        map.put("asOf", "2026-12-04T10:15:00+08:00");
        map.put("stale", false);
        map.put("error", last == null ? "quote_unavailable" : null);
        return map;
    }

    private String registerAndLogin() throws Exception {
        String username = "ap_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("token").asText();
    }
}
