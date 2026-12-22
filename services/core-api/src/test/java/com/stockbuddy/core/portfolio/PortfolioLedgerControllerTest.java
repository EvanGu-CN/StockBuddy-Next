package com.stockbuddy.core.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.client.AiEngineClient;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * H-02 end-to-end ledger: buy → buy+fee → dividend → partial sell, delete + rebuild, cash
 * linkage, summary and XIRR exposure.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PortfolioLedgerControllerTest {

    private static final AtomicInteger SECID_SEQ = new AtomicInteger(850000);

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
    void ledgerRebuildDeleteAndSummaryFollowTheGoldenSequence() throws Exception {
        stubQuotes("14.00");
        String token = registerAndLogin();
        String secid = aSecid();
        updateCash(token, "CNY", "20000").andExpect(status().isOk());

        postTransaction(token, null, "中国平安", "A_SHARE", secid, "BUY", "2025-01-01",
                "100", "10", "0", null, "期初买入");
        postTransaction(token, null, "中国平安", "A_SHARE", secid, "BUY", "2025-07-01",
                "100", "12", "10", null, "加仓");
        postTransaction(token, null, "中国平安", "A_SHARE", secid, "DIVIDEND", "2025-10-01",
                "0", "0", "0", "100", "现金分红");
        long sellId = postTransaction(token, null, "中国平安", "A_SHARE", secid, "SELL", "2026-01-01",
                "50", "15", "5", null, "部分卖出");

        mockMvc.perform(get("/api/v2/holdings").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].quantity").value(150.0000))
                .andExpect(jsonPath("$.data[0].averageCost").value(11.0500))
                .andExpect(jsonPath("$.data[0].costValue").value(1657.5000));

        mockMvc.perform(get("/api/v2/holdings/transactions").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(4))
                .andExpect(jsonPath("$.data[0].txType").value("SELL"))
                .andExpect(jsonPath("$.data[0].realizedPnl").value(192.5000));

        mockMvc.perform(get("/api/v2/holdings/summary").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currencies[0].currency").value("CNY"))
                .andExpect(jsonPath("$.data.currencies[0].cash").value(18635.0000))
                .andExpect(jsonPath("$.data.currencies[0].marketValue").value(2100.0000))
                .andExpect(jsonPath("$.data.currencies[0].costValue").value(1657.5000))
                .andExpect(jsonPath("$.data.currencies[0].unrealizedPnl").value(442.5000))
                .andExpect(jsonPath("$.data.currencies[0].realizedPnl").value(192.5000))
                .andExpect(jsonPath("$.data.currencies[0].totalAssets").value(20735.0000))
                .andExpect(jsonPath("$.data.currencies[0].xirr").isNotEmpty())
                .andExpect(jsonPath("$.data.currencies[0].quoteMissing").value(false))
                .andExpect(jsonPath("$.data.quotes['A_SHARE:" + secid + "']").value(14.00))
                .andExpect(jsonPath("$.data.fxNote").isNotEmpty());

        // deleting the sell must roll the position and cash back
        mockMvc.perform(delete("/api/v2/holdings/transactions/" + sellId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v2/holdings").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data[0].quantity").value(200.0000))
                .andExpect(jsonPath("$.data[0].averageCost").value(11.0500));
        mockMvc.perform(get("/api/v2/holdings/cash").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data[0].availableCash").value(17890.0000));

        // rebuild is idempotent and never touches cash
        mockMvc.perform(post("/api/v2/holdings/rebuild").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].quantity").value(200.0000))
                .andExpect(jsonPath("$.data[0].averageCost").value(11.0500));
        mockMvc.perform(get("/api/v2/holdings/cash").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data[0].availableCash").value(17890.0000));
    }

    @Test
    void missingQuoteMakesMarketValueAndXirrNull() throws Exception {
        stubQuotes(null);
        String token = registerAndLogin();
        String secid = aSecid();
        updateCash(token, "CNY", "5000").andExpect(status().isOk());
        postTransaction(token, null, "中国平安", "A_SHARE", secid, "BUY", "2025-01-01",
                "100", "10", "0", null, null);

        mockMvc.perform(get("/api/v2/holdings/summary").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currencies[0].cash").value(4000.0000))
                .andExpect(jsonPath("$.data.currencies[0].marketValue").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.currencies[0].unrealizedPnl").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.currencies[0].totalAssets").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.currencies[0].xirr").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.currencies[0].quoteMissing").value(true));
    }

    @Test
    void buyWithoutCashIsRejected() throws Exception {
        String token = registerAndLogin();
        String secid = aSecid();
        mockMvc.perform(post("/api/v2/holdings/transactions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(transactionPayload(null, "中国平安", "A_SHARE", secid, "BUY",
                                "2025-01-01", "100", "10", "0", null, null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void oversellIsRejectedAndDoesNotChangeTheSnapshot() throws Exception {
        String token = registerAndLogin();
        String secid = aSecid();
        updateCash(token, "CNY", "5000").andExpect(status().isOk());
        postTransaction(token, null, "中国平安", "A_SHARE", secid, "BUY", "2025-01-01",
                "100", "10", "0", null, null);

        mockMvc.perform(post("/api/v2/holdings/transactions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(transactionPayload(null, "中国平安", "A_SHARE", secid, "SELL",
                                "2025-02-01", "101", "11", "0", null, null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(get("/api/v2/holdings").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data[0].quantity").value(100.0000));
    }

    @Test
    void crossUserTransactionDeleteIsNotFound() throws Exception {
        String owner = registerAndLogin();
        String other = registerAndLogin();
        String secid = aSecid();
        updateCash(owner, "CNY", "5000").andExpect(status().isOk());
        long txId = postTransaction(owner, null, "中国平安", "A_SHARE", secid, "BUY", "2025-01-01",
                "100", "10", "0", null, null);

        mockMvc.perform(delete("/api/v2/holdings/transactions/" + txId)
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
    }

    @Test
    void editTransactionRebuildsHoldingAndNormalizesDividendCashAmount() throws Exception {
        String token = registerAndLogin();
        String other = registerAndLogin();
        String secid = aSecid();
        updateCash(token, "CNY", "5000").andExpect(status().isOk());
        long buyId = postTransaction(token, null, "中国平安", "A_SHARE", secid, "BUY", "2025-01-01",
                "100", "10", "0", null, null);
        // Edit BUY from 100 @ 10 to 200 @ 12 -> cash 5000 -> 2600
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v2/holdings/transactions/" + buyId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(transactionPayload(null, "中国平安", "A_SHARE", secid, "BUY", "2025-01-01",
                                "200", "12", "0", null, "修正数量")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.quantity").value(200))
                .andExpect(jsonPath("$.data.price").value(12));

        // Cross-user PUT -> 404
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v2/holdings/transactions/" + buyId)
                        .header("Authorization", "Bearer " + other)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(transactionPayload(null, "中国平安", "A_SHARE", secid, "BUY", "2025-01-01",
                                "1", "1", "0", null, "越权")))
                .andExpect(status().isNotFound());

        // Dividend with stray qty/price normalizes quantity & price to 0 when cashAmount provided
        long divId = postTransaction(token, null, "中国平安", "A_SHARE", secid, "DIVIDEND", "2025-02-01",
                "100", "53.69", "0", "100", "实测小额分红");
        mockMvc.perform(get("/api/v2/holdings/transactions")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + divId + ")].quantity").value(org.hamcrest.Matchers.contains(0.0)))
                .andExpect(jsonPath("$.data[?(@.id == " + divId + ")].cashAmount").value(org.hamcrest.Matchers.contains(100.0)));
    }

    @Test
    void adjustmentRequiresANote() throws Exception {
        String token = registerAndLogin();
        String secid = aSecid();
        updateCash(token, "CNY", "5000").andExpect(status().isOk());
        postTransaction(token, null, "中国平安", "A_SHARE", secid, "BUY", "2025-01-01",
                "100", "10", "0", null, null);

        mockMvc.perform(post("/api/v2/holdings/transactions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(transactionPayload(null, "中国平安", "A_SHARE", secid, "ADJUSTMENT",
                                "2025-02-01", "-10", "10", "0", null, "")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    // ------------------------------------------------------------------ helpers

    @SuppressWarnings("unchecked")
    private void stubQuotes(String last) {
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
                snapshot.put("changePct", "1.00");
                snapshot.put("source", "TENCENT");
                snapshot.put("asOf", "2026-12-04T10:15:00+08:00");
                snapshot.put("stale", false);
                snapshot.put("error", last == null ? "quote_unavailable" : null);
                return snapshot;
            }).toList();
            return Map.of("items", snapshots, "sourceHealth", last == null ? "DOWN" : "OK",
                    "asOf", "2026-12-04T10:15:00+08:00");
        });
    }

    private long postTransaction(String token, Long holdingId, String name, String market, String secid,
                                 String type, String date, String qty, String price, String fee,
                                 String cashAmount, String note) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v2/holdings/transactions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(transactionPayload(holdingId, name, market, secid, type, date,
                                qty, price, fee, cashAmount, note)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asLong();
    }

    private String transactionPayload(Long holdingId, String name, String market, String secid,
                                      String type, String date, String qty, String price, String fee,
                                      String cashAmount, String note) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (holdingId != null) {
            payload.put("holdingId", holdingId);
        }
        payload.put("stockName", name);
        payload.put("market", market);
        payload.put("secid", secid);
        payload.put("txType", type);
        payload.put("tradeDate", date);
        payload.put("quantity", qty);
        payload.put("price", price);
        payload.put("fee", fee);
        if (cashAmount != null) {
            payload.put("cashAmount", cashAmount);
        }
        if (note != null) {
            payload.put("note", note);
        }
        return objectMapper.writeValueAsString(payload);
    }

    private org.springframework.test.web.servlet.ResultActions updateCash(String token, String currency,
                                                                         String amount) throws Exception {
        return mockMvc.perform(put("/api/v2/holdings/cash")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of(
                        "currency", currency, "availableCash", amount))));
    }

    private String registerAndLogin() throws Exception {
        String username = "ledger_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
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
