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
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class StockResolveControllerTest {

    private static final String RESOLVE_PATH = "/api/v2/stocks/resolve";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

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
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(get(RESOLVE_PATH).param("q", "中国平安"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void sameCompanyYieldsIndependentAShareAndHkCandidates() throws Exception {
        String token = registerAndLogin();
        when(aiEngineClient.resolveStocks(any())).thenReturn(resolvePayload(
                candidate("A_SHARE", "1.601318", "中国平安", "CNY", "沪A"),
                candidate("HK_STOCK", "116.02318", "中国平安", "HKD", "港股")));

        mockMvc.perform(get(RESOLVE_PATH).param("q", "中国平安").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.query").value("中国平安"))
                .andExpect(jsonPath("$.data.sourceHealth").value("OK"))
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.data.items[0].market").value("A_SHARE"))
                .andExpect(jsonPath("$.data.items[0].secid").value("1.601318"))
                .andExpect(jsonPath("$.data.items[0].currency").value("CNY"))
                .andExpect(jsonPath("$.data.items[0].inWatchlist").value(false))
                .andExpect(jsonPath("$.data.items[1].market").value("HK_STOCK"))
                .andExpect(jsonPath("$.data.items[1].secid").value("116.02318"))
                .andExpect(jsonPath("$.data.items[1].currency").value("HKD"));
    }

    @Test
    void watchlistFlagIsScopedToTheCaller() throws Exception {
        String owner = registerAndLogin();
        String other = registerAndLogin();
        createStock(owner, "中国平安", "A_SHARE", "1.601318");
        when(aiEngineClient.resolveStocks(any())).thenReturn(resolvePayload(
                candidate("A_SHARE", "1.601318", "中国平安", "CNY", "沪A"),
                candidate("HK_STOCK", "116.02318", "中国平安", "HKD", "港股")));

        mockMvc.perform(get(RESOLVE_PATH).param("q", "中国平安").header("Authorization", "Bearer " + owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].inWatchlist").value(true))
                .andExpect(jsonPath("$.data.items[1].inWatchlist").value(false));

        mockMvc.perform(get(RESOLVE_PATH).param("q", "中国平安").header("Authorization", "Bearer " + other))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].inWatchlist").value(false));
    }

    @Test
    void rowsThatViolateTheMarketShapeAreDropped() throws Exception {
        String token = registerAndLogin();
        when(aiEngineClient.resolveStocks(any())).thenReturn(resolvePayload(
                candidate("A_SHARE", "116.00700", "中国平安", "CNY", "沪A"),
                candidate("US_STOCK", "105.AAPL", "苹果", "USD", "美股"),
                candidate("HK_STOCK", "116.00700", "腾讯控股", "HKD", "港股")));

        mockMvc.perform(get(RESOLVE_PATH).param("q", "腾讯").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].secid").value("116.00700"))
                .andExpect(jsonPath("$.data.items[0].currency").value("HKD"));
    }

    @Test
    void limitIsAppliedAndCapped() throws Exception {
        String token = registerAndLogin();
        when(aiEngineClient.resolveStocks(any())).thenReturn(resolvePayload(
                candidate("A_SHARE", "1.601318", "中国平安", "CNY", "沪A"),
                candidate("A_SHARE", "1.600036", "招商银行", "CNY", "沪A"),
                candidate("HK_STOCK", "116.03968", "招商银行", "HKD", "港股")));

        MvcResult result = mockMvc.perform(get(RESOLVE_PATH)
                        .param("q", "银行").param("limit", "2")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("data").path("items").get(1).path("secid").asText()).isEqualTo("1.600036");
    }

    @Test
    void blankKeywordIsRejectedWith400() throws Exception {
        String token = registerAndLogin();
        mockMvc.perform(get(RESOLVE_PATH).param("q", "   ").header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void upstreamOutageDegradesToAnExplicitEmptyResult() throws Exception {
        String token = registerAndLogin();
        when(aiEngineClient.resolveStocks(any()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "search down"));

        mockMvc.perform(get(RESOLVE_PATH).param("q", "中国平安").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceHealth").value("DOWN"))
                .andExpect(jsonPath("$.data.items.length()").value(0));
    }

    private static Map<String, Object> candidate(String market, String secid, String name,
                                                 String currency, String board) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("market", market);
        row.put("secid", secid);
        row.put("name", name);
        row.put("currency", currency);
        row.put("board", board);
        return row;
    }

    @SafeVarargs
    private static Map<String, Object> resolvePayload(Map<String, Object>... items) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", "中国平安");
        payload.put("items", new ArrayList<>(List.of(items)));
        return payload;
    }

    private String registerAndLogin() throws Exception {
        String username = "rs_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("token").asText();
    }

    private void createStock(String token, String name, String market, String secid) throws Exception {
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
        mockMvc.perform(post("/api/v2/stocks")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk());
    }
}
