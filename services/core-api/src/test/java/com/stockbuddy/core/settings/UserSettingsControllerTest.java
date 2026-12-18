package com.stockbuddy.core.settings;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.domain.engine.LadderSettings;
import com.stockbuddy.core.settings.service.SettingsService;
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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F-05: typed user settings fall back to system defaults, validate their boundaries and stay
 * isolated per user. The system ladder parameters come from the V9 seed rows.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UserSettingsControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SettingsService settingsService;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void anonymousRequestsAreRejected() throws Exception {
        mockMvc.perform(get("/api/v2/user/price-levels"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mockMvc.perform(put("/api/v2/user/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settings\":{\"ui.theme\":\"dark\"}}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void defaultsAreServedWithoutWritingARow() throws Exception {
        String token = registerAndLogin();

        mockMvc.perform(get("/api/v2/user/price-levels").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.buyLevels").value(4))
                .andExpect(jsonPath("$.data.sellLevels").value(3))
                .andExpect(jsonPath("$.data.custom").value(false));

        mockMvc.perform(get("/api/v2/user/trading-space-settings").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.threshold1").value(20.0))
                .andExpect(jsonPath("$.data.threshold2").value(30.0))
                .andExpect(jsonPath("$.data.threshold3").value(50.0))
                .andExpect(jsonPath("$.data.custom").value(false))
                .andExpect(jsonPath("$.data.hint").isNotEmpty());

        mockMvc.perform(get("/api/v2/user/price-ladder-auto").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.mode").value("AUTO"))
                .andExpect(jsonPath("$.data.custom").value(false));

        mockMvc.perform(get("/api/v2/user/settings").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void priceLevelsAreValidatedAndIsolatedPerUser() throws Exception {
        String alice = registerAndLogin();
        String bob = registerAndLogin();

        mockMvc.perform(put("/api/v2/user/price-levels")
                        .header("Authorization", "Bearer " + alice)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"buyLevels\":5,\"sellLevels\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.buyLevels").value(5))
                .andExpect(jsonPath("$.data.custom").value(true));

        mockMvc.perform(get("/api/v2/user/price-levels").header("Authorization", "Bearer " + alice))
                .andExpect(jsonPath("$.data.buyLevels").value(5))
                .andExpect(jsonPath("$.data.sellLevels").value(2));
        mockMvc.perform(get("/api/v2/user/price-levels").header("Authorization", "Bearer " + bob))
                .andExpect(jsonPath("$.data.buyLevels").value(4))
                .andExpect(jsonPath("$.data.custom").value(false));

        mockMvc.perform(put("/api/v2/user/price-levels")
                        .header("Authorization", "Bearer " + alice)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"buyLevels\":6,\"sellLevels\":2}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void tradingSpaceThresholdsMustBeStrictlyIncreasing() throws Exception {
        String token = registerAndLogin();

        mockMvc.perform(put("/api/v2/user/trading-space-settings")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"threshold1\":35,\"threshold2\":30,\"threshold3\":50}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(put("/api/v2/user/trading-space-settings")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"threshold1\":15.5,\"threshold2\":25,\"threshold3\":40}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.threshold1").value(15.5))
                .andExpect(jsonPath("$.data.custom").value(true));

        mockMvc.perform(get("/api/v2/user/trading-space-settings").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.threshold1").value(15.5))
                .andExpect(jsonPath("$.data.threshold3").value(40.0));
    }

    @Test
    void ladderAutoModeAndStepAreValidated() throws Exception {
        String token = registerAndLogin();

        mockMvc.perform(put("/api/v2/user/price-ladder-auto")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false,\"mode\":\"MANUAL\",\"stepPct\":3}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(put("/api/v2/user/price-ladder-auto")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false,\"mode\":\"FIXED\",\"stepPct\":5.5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false))
                .andExpect(jsonPath("$.data.mode").value("FIXED"))
                .andExpect(jsonPath("$.data.stepPct").value(5.5));

        mockMvc.perform(get("/api/v2/user/price-ladder-auto").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.enabled").value(false))
                .andExpect(jsonPath("$.data.mode").value("FIXED"))
                .andExpect(jsonPath("$.data.custom").value(true));

        // an out-of-range step is rejected before it can reach storage
        mockMvc.perform(put("/api/v2/user/price-ladder-auto")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"mode\":\"FIXED\",\"stepPct\":50}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void freeFormSettingsRoundTripAndNullDeletes() throws Exception {
        String token = registerAndLogin();

        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("columns", java.util.List.of("decision", "price"));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("watchlist.defaultSort", "decision");
        payload.put("watchlist.columns", nested);
        payload.put("ui.density", 2);

        mockMvc.perform(put("/api/v2/user/settings")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("settings", payload))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data['watchlist.defaultSort']").value("decision"))
                .andExpect(jsonPath("$.data['ui.density']").value(2));

        // null removes a key instead of storing a JSON null
        mockMvc.perform(put("/api/v2/user/settings")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settings\":{\"ui.density\":null}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data['ui.density']").doesNotExist())
                .andExpect(jsonPath("$.data['watchlist.defaultSort']").value("decision"));

        mockMvc.perform(put("/api/v2/user/settings")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settings\":{\"bad key!\":1}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void systemLadderParametersComeFromTheSeededRows() {
        LadderSettings settings = settingsService.ladderSettings();

        assertThat(settings.staleDays()).isEqualTo(90);
        assertThat(settings.baseMarginPct()).isEqualByComparingTo("10");
        assertThat(settings.minGapPct()).isEqualByComparingTo("2");
        assertThat(settings.maxSpread()).isEqualTo(6);
        assertThat(settings.uncertaintyExtra("LOW")).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(settings.uncertaintyExtra("MEDIUM")).isEqualByComparingTo("3");
        assertThat(settings.uncertaintyExtra("HIGH")).isEqualByComparingTo("5");
        assertThat(settings.allowHighUncertainty()).isTrue();
    }

    // ------------------------------------------------------------------ helpers

    private String registerAndLogin() throws Exception {
        String username = "set_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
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
