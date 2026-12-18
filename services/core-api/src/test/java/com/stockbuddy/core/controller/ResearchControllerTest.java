package com.stockbuddy.core.controller;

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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ResearchControllerTest {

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
    void createListAndDetailAreUserScoped() throws Exception {
        String token = registerAndLogin();

        MvcResult created = mockMvc.perform(post("/api/v2/research/runs")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody("COMPANY_DEEP", "贵州茅台", "深度研究其护城河与估值")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.batchType").value("RESEARCH"))
                .andExpect(jsonPath("$.data.pointsCharged").value(1))
                .andExpect(jsonPath("$.data.items[0].status").value("PENDING"))
                .andReturn();
        String batchId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("batchId").asText();

        mockMvc.perform(get("/api/v2/research/runs")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].batchId").value(batchId));

        mockMvc.perform(get("/api/v2/research/runs/{batchId}", batchId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batch.batchId").value(batchId))
                .andExpect(jsonPath("$.data.reports.length()").value(0));
    }

    @Test
    void anotherUserCannotReadOrCancelSomeoneElsesRun() throws Exception {
        String ownerToken = registerAndLogin();
        String otherToken = registerAndLogin();

        MvcResult created = mockMvc.perform(post("/api/v2/research/runs")
                        .header("Authorization", "Bearer " + ownerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody("ASK_DYP", "腾讯控股", "段永平会怎么看腾讯？")))
                .andExpect(status().isOk())
                .andReturn();
        String batchId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("batchId").asText();

        mockMvc.perform(get("/api/v2/research/runs/{batchId}", batchId)
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        mockMvc.perform(post("/api/v2/research/runs/{batchId}/cancel", batchId)
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isNotFound());
    }

    @Test
    void cancelMovesRunningBatchIntoCancelling() throws Exception {
        String token = registerAndLogin();
        MvcResult created = mockMvc.perform(post("/api/v2/research/runs")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody("COMPANY_DEEP", "贵州茅台", "研究结论")))
                .andExpect(status().isOk())
                .andReturn();
        String batchId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("batchId").asText();

        mockMvc.perform(post("/api/v2/research/runs/{batchId}/cancel", batchId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v2/research/runs/{batchId}", batchId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batch.status").value("CANCELLING"));
    }

    @Test
    void multiAgentMethodTypeIsAccepted() throws Exception {
        String token = registerAndLogin();
        mockMvc.perform(post("/api/v2/research/runs")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody("TEAM_MULTI_AGENT", "贵州茅台", "多 Agent 研究")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batchType").value("RESEARCH"))
                .andExpect(jsonPath("$.data.items.length()").value(1));
    }

    @Test
    void unsupportedMethodTypeIsRejected() throws Exception {
        String token = registerAndLogin();
        mockMvc.perform(post("/api/v2/research/runs")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody("FREE_CHAT", "贵州茅台", "任意问题")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(post("/api/v2/research/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody("COMPANY_DEEP", "贵州茅台", "未登录")))
                .andExpect(status().isUnauthorized());
    }

    private String requestBody(String methodType, String stockName, String question) throws Exception {
        return objectMapper.writeValueAsString(Map.of(
                "methodType", methodType,
                "market", "A_SHARE",
                "secid", "1.600519",
                "stockName", stockName,
                "question", question));
    }

    private String registerAndLogin() throws Exception {
        String username = "rs_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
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
