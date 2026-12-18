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
class QuoteControllerTest {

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
    void clearQuotes() {
        reset(aiEngineClient);
        Set<String> keys = redisTemplate.keys("sb2:q:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    @Test
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(get("/api/v2/quotes").param("targets", "A_SHARE:1.601318"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void batchReturnsDecimalStringsAndExplicitNulls() throws Exception {
        String token = registerAndLogin();
        when(aiEngineClient.batchQuotes(any())).thenReturn(batch(
                snapshot("A_SHARE", "1.601318", "55.03", "CNY", "TENCENT", null)));

        mockMvc.perform(get("/api/v2/quotes")
                        .param("targets", "A_SHARE:1.601318")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.sourceHealth").value("OK"))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].market").value("A_SHARE"))
                .andExpect(jsonPath("$.data.items[0].last").value("55.03"))
                .andExpect(jsonPath("$.data.items[0].pe").value("9.80"))
                .andExpect(jsonPath("$.data.items[0].dividendYield").value(nullValue()))
                .andExpect(jsonPath("$.data.items[0].stale").value(false));
    }

    @Test
    void upstreamOutageStillAnswers200WithDownHealth() throws Exception {
        String token = registerAndLogin();
        when(aiEngineClient.batchQuotes(any()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "all sources down"));

        mockMvc.perform(get("/api/v2/quotes")
                        .param("targets", "A_SHARE:1.601318,HK_STOCK:116.00700")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceHealth").value("DOWN"))
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.data.items[0].last").value(nullValue()))
                .andExpect(jsonPath("$.data.items[0].marketCap").value(nullValue()))
                .andExpect(jsonPath("$.data.items[1].last").value(nullValue()));
    }

    @Test
    void malformedTargetsAreRejectedWith400() throws Exception {
        String token = registerAndLogin();
        mockMvc.perform(get("/api/v2/quotes")
                        .param("targets", "A_SHARE")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(get("/api/v2/quotes")
                        .param("targets", "A_SHARE:116.00700")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void refreshBypassesCacheAndIsThrottled() throws Exception {
        String token = registerAndLogin();
        when(aiEngineClient.batchQuotes(any())).thenReturn(batch(
                snapshot("A_SHARE", "1.601318", "55.03", "CNY", "TENCENT", null)));

        MvcResult refreshed = mockMvc.perform(post("/api/v2/quotes/refresh")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targets\":\"A_SHARE:1.601318\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].last").value("55.03"))
                .andReturn();

        JsonNode body = objectMapper.readTree(refreshed.getResponse().getContentAsString());
        assertThat(body.path("success").asBoolean()).isTrue();

        // 3 refreshes are allowed per window; the 5th call within the window must be throttled
        int throttled = 0;
        for (int i = 0; i < 5; i++) {
            MvcResult result = mockMvc.perform(post("/api/v2/quotes/refresh")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"targets\":\"A_SHARE:1.601318\"}"))
                    .andReturn();
            if (result.getResponse().getStatus() == 429) {
                throttled++;
            }
        }
        assertThat(throttled).isGreaterThan(0);
        mockMvc.perform(post("/api/v2/quotes/refresh")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targets\":\"A_SHARE:1.601318\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
    }

    @Test
    void upstreamIsOnlyCalledOnceForRepeatedReads() throws Exception {
        String token = registerAndLogin();
        when(aiEngineClient.batchQuotes(any())).thenReturn(batch(
                snapshot("HK_STOCK", "116.00700", "339.60", "HKD", "TENCENT", null)));

        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/v2/quotes")
                            .param("targets", "HK_STOCK:116.00700")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].currency").value("HKD"));
        }
        verify(aiEngineClient, times(1)).batchQuotes(any());
    }

    private static Map<String, Object> snapshot(String market, String secid, String last,
                                                String currency, String source, String dividendYield) {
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
        map.put("dividendYield", dividendYield);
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

    private String registerAndLogin() throws Exception {
        String username = "qt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode node = objectMapper.readTree(result.getResponse().getContentAsString());
        return node.path("data").path("token").asText();
    }
}
