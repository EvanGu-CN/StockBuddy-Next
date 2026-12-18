package com.stockbuddy.core.platform;

import com.fasterxml.jackson.databind.JsonNode;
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

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SystemLimitsControllerTest {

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
        mockMvc.perform(get("/api/v2/system/limits"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void limitsReflectTheLiveConfiguration() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v2/system/limits")
                        .header("Authorization", login()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.weeklyPointsLimit").value(200))
                .andExpect(jsonPath("$.data.maxConcurrentBatches").value(3))
                .andExpect(jsonPath("$.data.rateLimitPerMinute").value(30))
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        // 与 application.yml 中 quote / market 的刷新限流保持一致，不写死在前端
        assertThat(data.path("quoteRefreshLimit").asInt()).isEqualTo(3);
        assertThat(data.path("quoteRefreshWindowSeconds").asInt()).isEqualTo(10);
        assertThat(data.path("marketRefreshLimit").asInt()).isEqualTo(3);
        assertThat(data.path("indexMinSamples").asInt()).isEqualTo(250);
        assertThat(data.path("engineVersion").asText()).isNotBlank();
    }

    private String login() throws Exception {
        String username = "lim_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn();
        String token = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("token").asText();
        return "Bearer " + token;
    }
}
