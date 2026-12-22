package com.stockbuddy.core.alert;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.domain.entity.Alert;
import com.stockbuddy.core.domain.entity.User;
import com.stockbuddy.core.domain.mapper.AlertMapper;
import com.stockbuddy.core.domain.mapper.UserMapper;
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

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * I-01 alert API: inbox, unread count, read/read-all, per-user isolation and settings
 * validation. Alerts are inserted directly because the scanner owns its own state-machine
 * test; this test owns the HTTP contract.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AlertControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AlertMapper alertMapper;

    @Autowired
    private UserMapper userMapper;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void anonymousRequestsAreRejected() throws Exception {
        mockMvc.perform(get("/api/v2/alerts")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v2/alerts/unread-count")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v2/alert-settings")).andExpect(status().isUnauthorized());
    }

    @Test
    void inboxUnreadCountAndReadFlags() throws Exception {
        Auth auth = registerAndLogin("alert_a");
        Long userId = userIdOf(auth.username());
        Long first = seedAlert(userId, "price:1:buy:1:2026-12-04");
        seedAlert(userId, "price:1:buy:2:2026-12-04");

        mockMvc.perform(get("/api/v2/alerts").header("Authorization", "Bearer " + auth.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].category").value("PRICE"));

        mockMvc.perform(get("/api/v2/alerts/unread-count")
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unreadCount").value(2));

        mockMvc.perform(post("/api/v2/alerts/" + first + "/read")
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v2/alerts/unread-count")
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(jsonPath("$.data.unreadCount").value(1));
        mockMvc.perform(get("/api/v2/alerts?unreadOnly=true")
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(jsonPath("$.data.length()").value(1));

        mockMvc.perform(post("/api/v2/alerts/read-all")
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.marked").value(1));
        mockMvc.perform(get("/api/v2/alerts/unread-count")
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(jsonPath("$.data.unreadCount").value(0));
    }

    @Test
    void demoAlertsAreExcludedFromInboxAndUnreadCount() throws Exception {
        Auth auth = registerAndLogin("alert_demo");
        Long userId = userIdOf(auth.username());
        seedAlert(userId, "price:3:buy:1:2026-12-22");
        Alert demo = new Alert();
        demo.setUserId(userId);
        demo.setStockId(1L);
        demo.setStockName("腾讯控股");
        demo.setMarket("HK_STOCK");
        demo.setSecid("116.00700");
        demo.setCategory("NEAR_PRICE");
        demo.setSeverity("INFO");
        demo.setEventKey("demo:near:" + userId + ":116.00700");
        demo.setTitle("【示例数据】腾讯控股接近买1预警");
        demo.setSummary("示例提醒不应占用未读");
        demo.setIsDemo(true);
        demo.setCreatedAt(LocalDateTime.now());
        alertMapper.insert(demo);

        mockMvc.perform(get("/api/v2/alerts/unread-count")
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unreadCount").value(1));
        mockMvc.perform(get("/api/v2/alerts?unreadOnly=true")
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].eventKey").doesNotExist());
        mockMvc.perform(get("/api/v2/alerts")
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].title").value("中国平安 买1档已触发"));
        mockMvc.perform(post("/api/v2/alerts/read-all")
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.marked").value(1));
        mockMvc.perform(get("/api/v2/alerts/unread-count")
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(jsonPath("$.data.unreadCount").value(0));
    }

    @Test
    void crossUserAlertReadIsNotFound() throws Exception {
        Auth owner = registerAndLogin("alert_owner");
        Long alertId = seedAlert(userIdOf(owner.username()), "price:2:buy:1:2026-12-04");

        Auth other = registerAndLogin("alert_other");
        mockMvc.perform(post("/api/v2/alerts/" + alertId + "/read")
                        .header("Authorization", "Bearer " + other.token()))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v2/alerts").header("Authorization", "Bearer " + other.token()))
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void settingsDefaultAndUpdateAreValidated() throws Exception {
        Auth auth = registerAndLogin("alert_settings");

        mockMvc.perform(get("/api/v2/alert-settings")
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.priceEnabled").value(true))
                .andExpect(jsonPath("$.data.nearTriggerEnabled").value(true))
                .andExpect(jsonPath("$.data.nearTriggerPct").value("1.00"))
                .andExpect(jsonPath("$.data.mutedStockIds.length()").value(0));

        mockMvc.perform(put("/api/v2/alert-settings")
                        .header("Authorization", "Bearer " + auth.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "priceEnabled", false,
                                "nearTriggerEnabled", true,
                                "nearTriggerPct", "2.50",
                                "mutedStockIds", List.of(12, 34)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.priceEnabled").value(false))
                .andExpect(jsonPath("$.data.nearTriggerPct").value("2.50"))
                .andExpect(jsonPath("$.data.mutedStockIds.length()").value(2));

        mockMvc.perform(put("/api/v2/alert-settings")
                        .header("Authorization", "Bearer " + auth.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nearTriggerPct\":0.05}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    // ------------------------------------------------------------------ helpers

    private Long seedAlert(Long userId, String eventKey) {
        Alert alert = new Alert();
        alert.setUserId(userId);
        alert.setStockId(1L);
        alert.setStockName("中国平安");
        alert.setMarket("A_SHARE");
        alert.setSecid("1.601318");
        alert.setCategory("PRICE");
        alert.setSeverity("WARNING");
        alert.setEventKey(eventKey);
        alert.setTitle("中国平安 买1档已触发");
        alert.setSummary("现价 49.00 ≤ 买1 50.00");
        alert.setTriggerValue(new BigDecimal("50.000"));
        alert.setCurrentValue(new BigDecimal("49.000"));
        alert.setCreatedAt(LocalDateTime.now());
        alertMapper.insert(alert);
        return alert.getId();
    }

    private Long userIdOf(String username) {
        User user = userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getUsername, username));
        assertThat(user).isNotNull();
        return user.getId();
    }

    private Auth registerAndLogin(String prefix) throws Exception {
        String username = prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", username, "password", "secret123"))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        return new Auth(body.path("data").path("token").asText(), username);
    }

    private record Auth(String token, String username) {
    }
}
