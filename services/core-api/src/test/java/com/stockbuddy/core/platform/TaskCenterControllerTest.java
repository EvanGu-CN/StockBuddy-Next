package com.stockbuddy.core.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.domain.entity.AiTaskItem;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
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

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * H-05 task center: unified list/detail/cancel over jobs and batches, plus the health run
 * submission path and user isolation.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TaskCenterControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private AiEngineClient aiEngineClient;

    @Autowired
    private AiTaskItemMapper taskItemMapper;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @BeforeEach
    void resetUpstream() {
        reset(aiEngineClient);
        stubQuote();
    }

    @Test
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(get("/api/v2/tasks")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v2/portfolio/health/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void healthJobAppearsInTaskCenterAndQueuedCancelRefunds() throws Exception {
        String token = registerAndLogin();
        seedHolding(token, "1.601318");

        MvcResult created = mockMvc.perform(post("/api/v2/portfolio/health/runs")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", "health-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"aiSource\":\"SITE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.jobType").value("HOLDING_HEALTH"))
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.pointsCharged").value(2))
                .andReturn();
        String jobId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("jobId").asText();

        mockMvc.perform(get("/api/v2/tasks").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(jobId))
                .andExpect(jsonPath("$.data[0].kind").value("JOB"))
                .andExpect(jsonPath("$.data[0].type").value("HOLDING_HEALTH"))
                .andExpect(jsonPath("$.data[0].pointsCharged").value(2));

        mockMvc.perform(get("/api/v2/tasks/" + jobId).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.task.kind").value("JOB"))
                .andExpect(jsonPath("$.data.job.jobId").value(jobId))
                .andExpect(jsonPath("$.data.batch").value(nullValue()));

        mockMvc.perform(get("/api/v2/tasks/jobs/" + jobId).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.jobId").value(jobId));

        mockMvc.perform(post("/api/v2/tasks/" + jobId + "/cancel")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v2/tasks/" + jobId).header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.job.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.job.pointsCharged").value(0))
                .andExpect(jsonPath("$.data.job.refunded").value(true));

        mockMvc.perform(get("/api/v2/points").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.balance").value(200));
    }

    @Test
    void pagedListFiltersByTypeAndStatusAndStaysUserScoped() throws Exception {
        String token = registerAndLogin();
        seedHolding(token, "1.601318");
        String batchId = createValuationBatch(token);
        String jobId = createHealthJob(token);

        mockMvc.perform(get("/api/v2/tasks/page").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.data.offset").value(0))
                .andExpect(jsonPath("$.data.limit").value(20));

        mockMvc.perform(get("/api/v2/tasks/page?type=VALUATION").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(batchId))
                .andExpect(jsonPath("$.data.items[0].kind").value("BATCH"));
        mockMvc.perform(get("/api/v2/tasks/page?type=HOLDING_HEALTH").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(jobId))
                .andExpect(jsonPath("$.data.items[0].kind").value("JOB"));
        mockMvc.perform(get("/api/v2/tasks/page?type=valuation").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.total").value(1));

        // 进行中分组覆盖两种模型的非终态；终态筛选不误命中
        mockMvc.perform(get("/api/v2/tasks/page?status=ACTIVE").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.total").value(2));
        mockMvc.perform(get("/api/v2/tasks/page?status=DONE").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.items.length()").value(0));

        // 分页：total 与筛选一致，页内不重复
        mockMvc.perform(get("/api/v2/tasks/page?limit=1&offset=0").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.items.length()").value(1));
        mockMvc.perform(get("/api/v2/tasks/page?limit=1&offset=1").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.items.length()").value(1));
        mockMvc.perform(get("/api/v2/tasks/page?limit=1&offset=999").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.items.length()").value(0));

        String other = registerAndLogin();
        mockMvc.perform(get("/api/v2/tasks/page").header("Authorization", "Bearer " + other))
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.items.length()").value(0));
        mockMvc.perform(get("/api/v2/tasks/page"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void batchDetailExposesTokensLatencyRefundAndErrorReason() throws Exception {
        String token = registerAndLogin();
        String batchId = createValuationBatch(token);
        AiTaskItem item = taskItemMapper.selectList(new LambdaQueryWrapper<AiTaskItem>()
                .eq(AiTaskItem::getBatchId, batchId)).get(0);
        item.setStatus("FAILED");
        item.setErrorCode("EVIDENCE_INSUFFICIENT");
        item.setErrorMessage("未检索到可用证据");
        item.setModelUsed("deepseek-chat");
        item.setRepairAttempts(2);
        item.setPromptTokens(1234);
        item.setCompletionTokens(567);
        item.setLatencyMs(8900);
        item.setUnitPoints(3);
        item.setRefunded(1);
        item.setDegraded(0);
        taskItemMapper.updateById(item);

        mockMvc.perform(get("/api/v2/tasks/" + batchId).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.task.refundedPoints").value(3))
                .andExpect(jsonPath("$.data.task.netPointsCharged").value(0))
                .andExpect(jsonPath("$.data.batch.items[0].errorCode").value("EVIDENCE_INSUFFICIENT"))
                .andExpect(jsonPath("$.data.batch.items[0].errorMessage").value("未检索到可用证据"))
                .andExpect(jsonPath("$.data.batch.items[0].modelUsed").value("deepseek-chat"))
                .andExpect(jsonPath("$.data.batch.items[0].repairAttempts").value(2))
                .andExpect(jsonPath("$.data.batch.items[0].promptTokens").value(1234))
                .andExpect(jsonPath("$.data.batch.items[0].completionTokens").value(567))
                .andExpect(jsonPath("$.data.batch.items[0].latencyMs").value(8900))
                .andExpect(jsonPath("$.data.batch.items[0].unitPoints").value(3))
                .andExpect(jsonPath("$.data.batch.items[0].refunded").value(true))
                .andExpect(jsonPath("$.data.batch.items[0].degraded").value(false));

        // Ensure TaskCenterService.page() also reads Integer refunded=1 cleanly (not Boolean.TRUE.equals).
        mockMvc.perform(get("/api/v2/tasks/page?type=VALUATION").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].id").value(batchId))
                .andExpect(jsonPath("$.data.items[0].refundedPoints").value(3))
                .andExpect(jsonPath("$.data.items[0].netPointsCharged").value(0));
    }

    @Test
    void existingValuationBatchIsStillVisibleThroughTheTaskCenter() throws Exception {
        String token = registerAndLogin();
        MvcResult created = mockMvc.perform(post("/api/v2/valuations/batches")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"aiSource\":\"SITE\",\"valuationMode\":\"QUICK\","
                                + "\"stocks\":[{\"market\":\"A_SHARE\",\"secid\":\"1.601318\","
                                + "\"stockName\":\"中国平安\"}]}"))
                .andExpect(status().isOk())
                .andReturn();
        String batchId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("batchId").asText();

        mockMvc.perform(get("/api/v2/tasks").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(batchId))
                .andExpect(jsonPath("$.data[0].kind").value("BATCH"))
                .andExpect(jsonPath("$.data[0].type").value("VALUATION"));

        mockMvc.perform(get("/api/v2/tasks/" + batchId).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.task.kind").value("BATCH"))
                .andExpect(jsonPath("$.data.batch.batchId").value(batchId))
                .andExpect(jsonPath("$.data.job").value(nullValue()));
    }

    @Test
    void crossUserJobDetailIsNotFound() throws Exception {
        String owner = registerAndLogin();
        seedHolding(owner, "1.601318");
        MvcResult created = mockMvc.perform(post("/api/v2/portfolio/health/runs")
                        .header("Authorization", "Bearer " + owner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"aiSource\":\"SITE\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String jobId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("jobId").asText();

        String other = registerAndLogin();
        mockMvc.perform(get("/api/v2/tasks/" + jobId).header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v2/tasks/" + jobId + "/cancel")
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
    }

    @Test
    void healthSubmissionWithoutHoldingsIsRejected() throws Exception {
        String token = registerAndLogin();
        mockMvc.perform(post("/api/v2/portfolio/health/runs")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"aiSource\":\"SITE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    // ------------------------------------------------------------------ helpers

    private String createValuationBatch(String token) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/v2/valuations/batches")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"aiSource\":\"SITE\",\"valuationMode\":\"QUICK\","
                                + "\"stocks\":[{\"market\":\"A_SHARE\",\"secid\":\"1.601318\","
                                + "\"stockName\":\"中国平安\"}]}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("batchId").asText();
    }

    private String createHealthJob(String token) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/v2/portfolio/health/runs")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", "health-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"aiSource\":\"SITE\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("jobId").asText();
    }

    private void seedHolding(String token, String secid) throws Exception {
        mockMvc.perform(put("/api/v2/holdings/cash")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currency\":\"CNY\",\"availableCash\":\"10000\"}"))
                .andExpect(status().isOk());
        Map<String, Object> holding = new LinkedHashMap<>();
        holding.put("stockName", "中国平安");
        holding.put("market", "A_SHARE");
        holding.put("secid", secid);
        holding.put("quantity", "100");
        holding.put("averageCost", "10");
        mockMvc.perform(post("/api/v2/holdings")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(holding)))
                .andExpect(status().isOk());
    }

    private void stubQuote() {
        when(aiEngineClient.batchQuotes(any())).thenReturn(Map.of("items", List.of(Map.of(
                "market", "A_SHARE", "secid", "1.601318", "currency", "CNY",
                "name", "中国平安", "last", "12.00", "changePct", "1.00",
                "source", "TENCENT", "asOf", "2026-12-04T10:15:00+08:00", "stale", false)),
                "sourceHealth", "OK", "asOf", "2026-12-04T10:15:00+08:00"));
    }

    private String registerAndLogin() throws Exception {
        String username = "task_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", username, "password", "secret123"))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        return body.path("data").path("token").asText();
    }
}
