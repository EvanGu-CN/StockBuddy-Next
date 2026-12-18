package com.stockbuddy.core.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * H-01: per-currency cash, A/H independent holdings, negative-cash guard and user isolation.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PortfolioControllerTest {

    private static final AtomicInteger SECID_SEQ = new AtomicInteger(800000);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(get("/api/v2/holdings"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v2/holdings/cash"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void cashIsSeparatedByCurrencyAndDefaultsToZero() throws Exception {
        String token = registerAndLogin();

        mockMvc.perform(get("/api/v2/holdings/cash").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].currency").value("CNY"))
                .andExpect(jsonPath("$.data[0].availableCash").value(0.0000))
                .andExpect(jsonPath("$.data[0].initialized").value(false))
                .andExpect(jsonPath("$.data[1].currency").value("HKD"));

        updateCash(token, "CNY", "1000.5000")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.availableCash").value(1000.5000));
        updateCash(token, "HKD", "200.0000").andExpect(status().isOk());

        mockMvc.perform(get("/api/v2/holdings/cash").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].availableCash").value(1000.5000))
                .andExpect(jsonPath("$.data[1].availableCash").value(200.0000));
    }

    @Test
    void negativeCashIsRejected() throws Exception {
        String token = registerAndLogin();
        updateCash(token, "CNY", "-1.0000")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void aShareAndHkHoldingsStayIndependent() throws Exception {
        String token = registerAndLogin();
        long aId = createHolding(token, "中国平安", "A_SHARE", "1.601318", "100", "55.1234");
        long hId = createHolding(token, "中国平安", "HK_STOCK", "116.00700", "200", "42.5000");

        mockMvc.perform(get("/api/v2/holdings").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].currency").value("CNY"))
                .andExpect(jsonPath("$.data[0].costValue").value(5512.3400))
                .andExpect(jsonPath("$.data[1].currency").value("HKD"))
                .andExpect(jsonPath("$.data[1].costValue").value(8500.0000));

        // updating the A-share never touches the HK row
        mockMvc.perform(put("/api/v2/holdings/" + aId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(holdingPayload("中国平安", "A_SHARE", "1.601318", "300", "50.0000")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.quantity").value(300.0000));

        mockMvc.perform(get("/api/v2/holdings").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data[0].quantity").value(300.0000))
                .andExpect(jsonPath("$.data[1].quantity").value(200.0000))
                .andExpect(jsonPath("$.data[1].id").value(hId));
    }

    @Test
    void duplicateHoldingIsConflict() throws Exception {
        String token = registerAndLogin();
        createHolding(token, "中国平安", "A_SHARE", "1.601318", "100", "55.0000");
        mockMvc.perform(post("/api/v2/holdings")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(holdingPayload("中国平安", "A_SHARE", "1.601318", "100", "55.0000")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));
    }

    @Test
    void crossUserHoldingIsNotFound() throws Exception {
        String owner = registerAndLogin();
        String other = registerAndLogin();
        long id = createHolding(owner, "中国平安", "A_SHARE", "1.601318", "100", "55.0000");

        mockMvc.perform(put("/api/v2/holdings/" + id)
                        .header("Authorization", "Bearer " + other)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(holdingPayload("偷来的", "A_SHARE", "1.601318", "1", "1.0000")))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/v2/holdings/" + id)
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
    }

    @Test
    void linkedWatchlistStockMustBelongToTheCaller() throws Exception {
        String owner = registerAndLogin();
        String other = registerAndLogin();
        long stockId = createWatchlistStock(owner);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stockId", stockId);
        payload.put("stockName", "中国平安");
        payload.put("market", "A_SHARE");
        payload.put("secid", "1.601318");
        payload.put("quantity", "100");
        payload.put("averageCost", "55.0000");
        mockMvc.perform(post("/api/v2/holdings")
                        .header("Authorization", "Bearer " + other)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isNotFound());
    }

    @Test
    void currencyMustMatchMarket() throws Exception {
        String token = registerAndLogin();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stockName", "中国平安");
        payload.put("market", "A_SHARE");
        payload.put("secid", "1.601318");
        payload.put("currency", "HKD");
        payload.put("quantity", "100");
        payload.put("averageCost", "55.0000");
        mockMvc.perform(post("/api/v2/holdings")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    // ------------------------------------------------------------------ helpers

    private org.springframework.test.web.servlet.ResultActions updateCash(String token, String currency,
                                                                         String amount) throws Exception {
        return mockMvc.perform(put("/api/v2/holdings/cash")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of(
                        "currency", currency, "availableCash", amount))));
    }

    private long createHolding(String token, String name, String market, String secid,
                               String quantity, String averageCost) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v2/holdings")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(holdingPayload(name, market, secid, quantity, averageCost)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asLong();
    }

    private String holdingPayload(String name, String market, String secid,
                                  String quantity, String averageCost) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stockName", name);
        payload.put("market", market);
        payload.put("secid", secid);
        payload.put("quantity", quantity);
        payload.put("averageCost", averageCost);
        return objectMapper.writeValueAsString(payload);
    }

    private long createWatchlistStock(String token) throws Exception {
        int n = 600000 + Math.abs(SECID_SEQ.incrementAndGet() % 300000);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "中国平安");
        payload.put("market", "A_SHARE");
        payload.put("secid", "1." + n);
        payload.put("buyLevelsCount", 1);
        payload.put("sellLevelsCount", 1);
        payload.put("buyPrice1", "55.00");
        payload.put("sellPrice1", "68.00");
        MvcResult result = mockMvc.perform(post("/api/v2/stocks")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asLong();
    }

    private String registerAndLogin() throws Exception {
        String username = "pf_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", username, "password", "secret123"))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }
}
