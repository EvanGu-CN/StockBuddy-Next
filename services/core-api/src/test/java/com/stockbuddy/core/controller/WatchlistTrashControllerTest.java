package com.stockbuddy.core.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F-02: recycle bin, restore and purge on top of the active-flag unique key.
 *
 * <p>The critical regression is "add → trash → add → trash" for the same
 * (A_SHARE, 1.601318): with the old {@code uk_user_market_secid (.., deleted)} key the
 * second trash collided, and the previous implementation worked around it by physically
 * deleting the older tombstone. The recycle bin must keep both rows.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WatchlistTrashControllerTest {

    private static final AtomicInteger SECID_SEQ = new AtomicInteger(700100);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void anonymousTrashRequestIsUnauthorized() throws Exception {
        mockMvc.perform(get("/api/v2/stocks/trash"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void theSameSymbolCanBeTrashedTwiceAndKeepsTwoRecycleBinRows() throws Exception {
        String token = registerAndLogin();
        String secid = nextSecid();

        long first = createStock(token, secid);
        mockMvc.perform(delete("/api/v2/stocks/" + first).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        // adding the same (market, secid) again must succeed because the trashed row is NULL-flagged
        long second = createStock(token, secid);
        assertThat(second).isNotEqualTo(first);
        mockMvc.perform(delete("/api/v2/stocks/" + second).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v2/stocks/trash").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].deletedAt").isNotEmpty());

        mockMvc.perform(get("/api/v2/stocks").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));

        // the active-flag contract is visible in storage: 1 = active, NULL = recycled
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT deleted, active_flag, deleted_at FROM stocks WHERE market = 'A_SHARE' AND secid = ?"
                        + " ORDER BY id", secid);
        assertThat(rows).hasSize(2);
        assertThat(rows).allSatisfy(row -> {
            assertThat(((Number) row.get("deleted")).intValue()).isEqualTo(1);
            assertThat(row.get("active_flag")).isNull();
            assertThat(row.get("deleted_at")).isNotNull();
        });
    }

    @Test
    void restoringIsRefusedWhileAnActiveRowOccupiesTheSameSymbol() throws Exception {
        String token = registerAndLogin();
        String secid = nextSecid();

        long trashed = createStock(token, secid);
        mockMvc.perform(delete("/api/v2/stocks/" + trashed).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        long active = createStock(token, secid);

        mockMvc.perform(post("/api/v2/stocks/" + trashed + "/restore-trash")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        // deleting the active row makes the restore possible again
        mockMvc.perform(delete("/api/v2/stocks/" + active).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v2/stocks/" + trashed + "/restore-trash")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(trashed))
                .andExpect(jsonPath("$.data.secid").value(secid));

        mockMvc.perform(get("/api/v2/stocks").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(trashed))
                .andExpect(jsonPath("$.data[0].buyPrice1").value(55.0));
        mockMvc.perform(get("/api/v2/stocks/trash").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.length()").value(1));
    }

    @Test
    void purgeOnlyWorksOnTheCallersOwnRecycleBinRow() throws Exception {
        String owner = registerAndLogin();
        String other = registerAndLogin();
        String secid = nextSecid();

        long stockId = createStock(owner, secid);
        // an active row cannot be purged — it must go through the recycle bin first
        mockMvc.perform(delete("/api/v2/stocks/" + stockId + "/purge")
                        .header("Authorization", "Bearer " + owner))
                .andExpect(status().isConflict());
        mockMvc.perform(delete("/api/v2/stocks/" + stockId).header("Authorization", "Bearer " + owner))
                .andExpect(status().isOk());

        // another user can neither see nor purge it
        mockMvc.perform(delete("/api/v2/stocks/" + stockId + "/purge")
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mockMvc.perform(get("/api/v2/stocks/trash").header("Authorization", "Bearer " + other))
                .andExpect(jsonPath("$.data.length()").value(0));

        mockMvc.perform(delete("/api/v2/stocks/" + stockId + "/purge")
                        .header("Authorization", "Bearer " + owner))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v2/stocks/trash").header("Authorization", "Bearer " + owner))
                .andExpect(jsonPath("$.data.length()").value(0));
        // physically gone: not restorable and not listed anywhere
        mockMvc.perform(post("/api/v2/stocks/" + stockId + "/restore-trash")
                        .header("Authorization", "Bearer " + owner))
                .andExpect(status().isNotFound());
        Integer remaining = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stocks WHERE id = ?", Integer.class, stockId);
        assertThat(remaining).isZero();
    }

    @Test
    void historyRestoreContractIsUnchangedByTheRecycleBin() throws Exception {
        String token = registerAndLogin();
        String secid = nextSecid();
        long stockId = createStock(token, secid);

        // a manual update writes one history snapshot (before/after)
        mockMvc.perform(put("/api/v2/stocks/" + stockId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(stockPayload(secid, "60.00", "75.00")))
                .andExpect(status().isOk());

        MvcResult history = mockMvc.perform(get("/api/v2/stocks/" + stockId + "/history")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andReturn();
        long historyId = objectMapper.readTree(history.getResponse().getContentAsString())
                .path("data").get(1).path("id").asLong();

        mockMvc.perform(post("/api/v2/stocks/" + stockId + "/restore")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"historyId\":" + historyId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(stockId))
                .andExpect(jsonPath("$.data.buyPrice1").value(55.0));
    }

    // ------------------------------------------------------------------ helpers

    private String stockPayload(String secid, String buy1, String sell1) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "中国平安");
        payload.put("market", "A_SHARE");
        payload.put("secid", secid);
        payload.put("buyLevelsCount", 1);
        payload.put("sellLevelsCount", 1);
        payload.put("buyPrice1", buy1);
        payload.put("sellPrice1", sell1);
        return objectMapper.writeValueAsString(payload);
    }

    private long createStock(String token, String secid) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v2/stocks")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(stockPayload(secid, "55.00", "68.00")))
                .andExpect(status().isOk())
                .andReturn();
        long id = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asLong();
        return id;
    }

    private String nextSecid() {
        return "1." + SECID_SEQ.incrementAndGet();
    }

    private String registerAndLogin() throws Exception {
        String username = "trash_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }
}
