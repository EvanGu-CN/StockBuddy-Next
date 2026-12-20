package com.stockbuddy.core.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.domain.entity.AiEvalCase;
import com.stockbuddy.core.domain.entity.AiEvalRun;
import com.stockbuddy.core.domain.mapper.AiEvalCaseMapper;
import com.stockbuddy.core.domain.mapper.AiEvalRunMapper;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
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

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EvalControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AiEvalRunMapper evalRunMapper;

    @Autowired
    private AiEvalCaseMapper evalCaseMapper;

    @MockBean
    private AiEngineClient aiEngineClient;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void evalRunsExposeSuccessRateAndGroundingCoverage() throws Exception {
        seedRun("v2.0.0", 27, false);

        String token = registerAndLogin();
        MvcResult result = mockMvc.perform(get("/api/v2/eval/runs")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        JsonNode target = findByEngineVersion(data, "v2.0.0");
        assertThat(target).isNotNull();
        assertThat(target.path("caseCount").asInt()).isEqualTo(30);
        assertThat(target.path("successRate").asDouble()).isEqualTo(90.0);
        assertThat(target.path("avgGroundingScore").asDouble()).isEqualTo(92.5);
        assertThat(target.path("engineVersion").asText()).isEqualTo("v2.0.0");
    }

    @Test
    void evalRunsExposeO03Metrics() throws Exception {
        seedRun("v2.0.0-o03", 28, true);

        String token = registerAndLogin();
        MvcResult result = mockMvc.perform(get("/api/v2/eval/runs")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        JsonNode target = findByEngineVersion(data, "v2.0.0-o03");
        assertThat(target).isNotNull();
        assertThat(target.path("successRate").asDouble()).isEqualTo(100.0);
        assertThat(target.path("refusalAccuracy").asDouble()).isEqualTo(100.0);
        assertThat(target.path("contractPassRate").asDouble()).isEqualTo(100.0);
        assertThat(target.path("valuationCitationCoverage").asDouble()).isEqualTo(98.5);
        assertThat(target.path("falseRefusalRate").asDouble()).isZero();
        assertThat(target.path("refusedCases").asInt()).isEqualTo(2);
        assertThat(target.path("expectedRefusalCases").asInt()).isEqualTo(2);
        assertThat(target.path("avgTotalTokens").asInt()).isEqualTo(291);
    }

    @Test
    void oneClickEvalRunReturnsTheNewlyPersistedBaseline() throws Exception {
        AiEvalRun run = seedRun("v2.0.0-run", 28, true);
        when(aiEngineClient.runEval()).thenReturn(Map.of("persisted", true, "total", 30));

        String token = registerAndLogin();
        mockMvc.perform(post("/api/v2/eval/run")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(run.getId()))
                .andExpect(jsonPath("$.data.refusalAccuracy").value(100.0))
                .andExpect(jsonPath("$.data.contractPassRate").value(100.0));
    }

    @Test
    void evalRunsAndTriggerRequireAuthentication() throws Exception {
        mockMvc.perform(get("/api/v2/eval/runs")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v2/eval/run")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v2/eval/runs/1/cases")).andExpect(status().isUnauthorized());
    }

    @Test
    void evalCasesEndpointReturnsRowsAnd404ForMissingRun() throws Exception {
        AiEvalRun run = seedRun("v2.0.0-cases", 29, true);
        AiEvalCase row = new AiEvalCase();
        row.setRunUid(run.getRunUid());
        row.setMarket("A_SHARE");
        row.setSecid("1.600519");
        row.setStockName("贵州茅台");
        row.setCategory("CONSUMER");
        row.setStructureStatus("OK");
        row.setLatencyMs(12);
        row.setPromptTokens(120);
        row.setCompletionTokens(40);
        row.setRepairAttempts(0);
        row.setDegraded(0);
        row.setWeightedValue(new BigDecimal("1600.000"));
        row.setCitationCount(2);
        row.setScore(new BigDecimal("95.00"));
        row.setCreatedAt(LocalDateTime.now());
        evalCaseMapper.insert(row);

        String token = registerAndLogin();
        mockMvc.perform(get("/api/v2/eval/runs/" + run.getId() + "/cases")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].stockName").value("贵州茅台"))
                .andExpect(jsonPath("$.data[0].market").value("A_SHARE"))
                .andExpect(jsonPath("$.data[0].citationCount").value(2));

        mockMvc.perform(get("/api/v2/eval/runs/9999999/cases")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound());
    }

    @Test
    void liveEvalModeValidatesModeAndForwardsLimit() throws Exception {
        AiEvalRun run = seedRun("v2.0.0-live", 5, true);
        when(aiEngineClient.runEval("LIVE", 5)).thenReturn(Map.of("persisted", true, "total", 5));

        String token = registerAndLogin();
        mockMvc.perform(post("/api/v2/eval/run?mode=INVALID")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v2/eval/run?mode=LIVE")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(run.getId()));
    }

    private JsonNode findByEngineVersion(JsonNode data, String engineVersion) {
        for (JsonNode node : data) {
            if (engineVersion.equals(node.path("engineVersion").asText())) {
                return node;
            }
        }
        return null;
    }

    private AiEvalRun seedRun(String engineVersion, int okCases, boolean withO03Metrics) {
        AiEvalRun run = new AiEvalRun();
        run.setRunUid("eval-" + UUID.randomUUID());
        run.setMode("DRY_RUN");
        run.setStrategy("two_stage");
        run.setDatasetName("fixed-30");
        run.setEngineVersion(engineVersion);
        run.setStatus("DONE");
        run.setTotalCases(30);
        run.setOkCases(okCases);
        run.setDegradedCases(0);
        run.setFailedCases(30 - okCases);
        run.setAvgLatencyMs(850);
        run.setAvgPromptTokens(120);
        run.setAvgCompletionTokens(80);
        run.setCitationCoverage(new BigDecimal("92.50"));
        if (withO03Metrics) {
            run.setSuccessRate(new BigDecimal("100.00"));
            run.setRefusedCases(2);
            run.setExpectedRefusalCases(2);
            run.setRefusalAccuracy(new BigDecimal("100.00"));
            run.setFalseRefusalRate(new BigDecimal("0.00"));
            run.setContractPassRate(new BigDecimal("100.00"));
            run.setValuationCitationCoverage(new BigDecimal("98.50"));
            run.setAvgTotalTokens(291);
        }
        run.setStartedAt(LocalDateTime.now());
        run.setFinishedAt(LocalDateTime.now());
        evalRunMapper.insert(run);
        return run;
    }

    private String registerAndLogin() throws Exception {
        String username = "ev_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", username, "password", "secret123"))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode node = objectMapper.readTree(result.getResponse().getContentAsString());
        return node.path("data").path("token").asText();
    }
}
