package com.stockbuddy.core.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.domain.entity.AiEvalCase;
import com.stockbuddy.core.domain.mapper.AiEvalCaseMapper;
import com.stockbuddy.core.service.FeedbackService;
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
class FeedbackControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AiEvalCaseMapper evalCaseMapper;

    @DynamicPropertySource
    static void redisProps(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void unauthenticatedRequestsAreRejected() throws Exception {
        mockMvc.perform(get("/api/v2/feedback"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/v2/feedback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetType", "VALUATION",
                                "targetId", "1",
                                "rating", "UP"
                        ))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void upsertIsolationScopeValidationAndIdempotentEvalPromotion() throws Exception {
        String userA = registerAndLogin();
        String userB = registerAndLogin();

        // 1. Invalid A/H scope -> 400
        mockMvc.perform(post("/api/v2/feedback")
                        .header("Authorization", "Bearer " + userA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetType", "VALUATION",
                                "targetId", "bad-scope",
                                "market", "HK_STOCK",
                                "secid", "1.601318",
                                "rating", "DOWN"
                        ))))
                .andExpect(status().isBadRequest());

        // 2. Submit UP then upsert same target to DOWN with NUMBER_ERROR
        mockMvc.perform(post("/api/v2/feedback")
                        .header("Authorization", "Bearer " + userA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetType", "VALUATION",
                                "targetId", "val-101",
                                "market", "A_SHARE",
                                "secid", "1.601318",
                                "stockName", "中国平安",
                                "rating", "UP"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rating").value("UP"));

        MvcResult downResult = mockMvc.perform(post("/api/v2/feedback")
                        .header("Authorization", "Bearer " + userA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetType", "VALUATION",
                                "targetId", "val-101",
                                "market", "A_SHARE",
                                "secid", "1.601318",
                                "stockName", "中国平安",
                                "rating", "DOWN",
                                "reasonTag", "NUMBER_ERROR",
                                "comment", "加权估值引用旧期净利润"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rating").value("DOWN"))
                .andExpect(jsonPath("$.data.reasonTag").value("NUMBER_ERROR"))
                .andReturn();
        long feedbackId = objectMapper.readTree(downResult.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        // Single row upserted, accurate counts
        mockMvc.perform(get("/api/v2/feedback")
                        .header("Authorization", "Bearer " + userA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalCount").value(1))
                .andExpect(jsonPath("$.data.upCount").value(0))
                .andExpect(jsonPath("$.data.downCount").value(1))
                .andExpect(jsonPath("$.data.items.length()").value(1));

        // /mine lookup returns existing vote
        mockMvc.perform(get("/api/v2/feedback/mine")
                        .param("targetType", "VALUATION")
                        .param("targetIds", "val-101,val-999")
                        .header("Authorization", "Bearer " + userA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data['val-101'].rating").value("DOWN"))
                .andExpect(jsonPath("$.data['val-101'].reasonTag").value("NUMBER_ERROR"));

        // 3. Strict user isolation: userB sees nothing and cannot promote userA's feedback (404)
        mockMvc.perform(get("/api/v2/feedback")
                        .header("Authorization", "Bearer " + userB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalCount").value(0))
                .andExpect(jsonPath("$.data.items.length()").value(0));

        mockMvc.perform(post("/api/v2/feedback/{id}/promote-eval", feedbackId)
                        .header("Authorization", "Bearer " + userB))
                .andExpect(status().isNotFound());

        // 4. Promote to Eval pool is idempotent
        long beforeCases = evalCaseMapper.selectCount(new LambdaQueryWrapper<AiEvalCase>()
                .eq(AiEvalCase::getRunUid, FeedbackService.BADCASE_RUN_UID));

        MvcResult promoted1 = mockMvc.perform(post("/api/v2/feedback/{id}/promote-eval", feedbackId)
                        .header("Authorization", "Bearer " + userA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PROMOTED_EVAL"))
                .andReturn();
        long evalCaseId1 = objectMapper.readTree(promoted1.getResponse().getContentAsString())
                .path("data").path("evalCaseId").asLong();
        assertThat(evalCaseId1).isPositive();

        MvcResult promoted2 = mockMvc.perform(post("/api/v2/feedback/{id}/promote-eval", feedbackId)
                        .header("Authorization", "Bearer " + userA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PROMOTED_EVAL"))
                .andReturn();
        long evalCaseId2 = objectMapper.readTree(promoted2.getResponse().getContentAsString())
                .path("data").path("evalCaseId").asLong();
        assertThat(evalCaseId2).isEqualTo(evalCaseId1);

        long afterCases = evalCaseMapper.selectCount(new LambdaQueryWrapper<AiEvalCase>()
                .eq(AiEvalCase::getRunUid, FeedbackService.BADCASE_RUN_UID));
        assertThat(afterCases).isEqualTo(beforeCases + 1);

        // 5. Reject promoting UP feedback or unbound feedback
        MvcResult upResult = mockMvc.perform(post("/api/v2/feedback")
                        .header("Authorization", "Bearer " + userA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetType", "ASK_DYP",
                                "targetId", "msg-up",
                                "market", "HK_STOCK",
                                "secid", "116.00700",
                                "rating", "UP"
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        long upId = objectMapper.readTree(upResult.getResponse().getContentAsString())
                .path("data").path("id").asLong();
        mockMvc.perform(post("/api/v2/feedback/{id}/promote-eval", upId)
                        .header("Authorization", "Bearer " + userA))
                .andExpect(status().isBadRequest());

        MvcResult unboundResult = mockMvc.perform(post("/api/v2/feedback")
                        .header("Authorization", "Bearer " + userA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetType", "ASK_DYP",
                                "targetId", "msg-unbound",
                                "rating", "DOWN",
                                "reasonTag", "OVER_CONSERVATIVE"
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        long unboundId = objectMapper.readTree(unboundResult.getResponse().getContentAsString())
                .path("data").path("id").asLong();
        mockMvc.perform(post("/api/v2/feedback/{id}/promote-eval", unboundId)
                        .header("Authorization", "Bearer " + userA))
                .andExpect(status().isBadRequest());

        // 6. Export returns scoped badcases JSON
        mockMvc.perform(get("/api/v2/feedback/eval-export")
                        .header("Authorization", "Bearer " + userA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dataset").value("user_badcases"))
                .andExpect(jsonPath("$.data.count").value(1))
                .andExpect(jsonPath("$.data.cases[0].secid").value("1.601318"))
                .andExpect(jsonPath("$.data.cases[0].category").value("NUMBER_ERROR"))
                .andExpect(jsonPath("$.data.cases[0].evalCaseId").value(evalCaseId1));
    }

    private String registerAndLogin() throws Exception {
        String username = "fb_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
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
