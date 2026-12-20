package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.controller.dto.AuthResponse;
import com.stockbuddy.core.controller.dto.BatchView;
import com.stockbuddy.core.controller.dto.ResearchRunRequest;
import com.stockbuddy.core.domain.entity.AiBatch;
import com.stockbuddy.core.domain.entity.AiTaskItem;
import com.stockbuddy.core.domain.entity.ResearchReport;
import com.stockbuddy.core.domain.mapper.AiBatchMapper;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
import com.stockbuddy.core.domain.mapper.ResearchReportMapper;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ResearchEventProcessorTest {

    @Autowired
    private AuthService authService;

    @Autowired
    private ResearchService researchService;

    @Autowired
    private ResearchEventProcessor processor;

    @Autowired
    private com.stockbuddy.core.research.service.ResearchLibraryService researchLibraryService;

    @Autowired
    private PointLedgerService pointLedgerService;

    @Autowired
    private ResearchReportMapper reportMapper;

    @Autowired
    private AiTaskItemMapper taskItemMapper;

    @Autowired
    private AiBatchMapper batchMapper;

    @Autowired
    private ObjectMapper objectMapper;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void successEventPersistsGroundedReportExactlyOnce() throws Exception {
        AuthResponse auth = register();
        BatchView batch = createRun(auth);
        String subTaskId = batch.items().get(0).subTaskId();
        String event = successEvent(subTaskId, batch.batchId(), auth.user().id());

        processor.process(event);
        processor.process(event);

        List<ResearchReport> reports = reportMapper.selectList(new LambdaQueryWrapper<ResearchReport>()
                .eq(ResearchReport::getBatchId, batch.batchId()));
        assertThat(reports).hasSize(1);
        assertThat(reports.get(0).getGroundingScore()).isEqualByComparingTo(new BigDecimal("100.00"));
        assertThat(reports.get(0).getNumericMismatch()).isZero();
        assertThat(reports.get(0).getSanitizedHtml()).doesNotContain("<script>");
        assertThat(reports.get(0).getAgentTraceJson()).contains("\"mode\":\"MULTI_AGENT\"")
                .contains("\"role\":\"financial\"");
        assertThat(reports.get(0).getSourceType()).isEqualTo("DEEP_RESEARCH");
        assertThat(reports.get(0).getTitle()).isNotBlank();
        assertThat(reports.get(0).getSummary()).isNotBlank();

        var detail = researchLibraryService.detail(auth.user().id(), reports.get(0).getId());
        assertThat(detail.methodType()).isEqualTo(reports.get(0).getMethodType());
        assertThat(detail.agentTraceJson()).contains("\"mode\":\"MULTI_AGENT\"");

        AiTaskItem item = item(subTaskId);
        assertThat(item.getStatus()).isEqualTo("SUCCEEDED");
        assertThat(item.getResultId()).isNotNull();
        assertThat(batchMapper.selectById(batch.batchId()).getStatus()).isEqualTo("DONE");
        assertThat(pointLedgerService.summary(auth.user().id()).balance()).isEqualTo(199);
    }

    @Test
    void failedEventRefundsResearchPointsOnce() throws Exception {
        AuthResponse auth = register();
        BatchView batch = createRun(auth);
        String subTaskId = batch.items().get(0).subTaskId();
        String event = objectMapper.writeValueAsString(Map.of(
                "subTaskId", subTaskId,
                "batchId", batch.batchId(),
                "batchType", "RESEARCH",
                "status", "FAILED",
                "errorCode", "RESEARCH_ERROR"));

        processor.process(event);
        processor.process(event);

        assertThat(item(subTaskId).getStatus()).isEqualTo("FAILED");
        assertThat(pointLedgerService.summary(auth.user().id()).balance()).isEqualTo(200);
        assertThat(reportMapper.selectCount(new LambdaQueryWrapper<ResearchReport>()
                .eq(ResearchReport::getBatchId, batch.batchId()))).isZero();
    }

    private AiTaskItem item(String subTaskId) {
        return taskItemMapper.selectOne(new LambdaQueryWrapper<AiTaskItem>()
                .eq(AiTaskItem::getSubTaskId, subTaskId));
    }

    private AuthResponse register() {
        return authService.register("r_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10),
                "secret123");
    }

    private BatchView createRun(AuthResponse auth) {
        return researchService.create(auth.user().id(), new ResearchRunRequest(
                "COMPANY_DEEP", "A_SHARE", "1.600519", "贵州茅台", "深度研究", "SITE"));
    }

    private String successEvent(String subTaskId, String batchId, Long userId) throws Exception {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("subTaskId", subTaskId);
        event.put("batchId", batchId);
        event.put("batchType", "RESEARCH");
        event.put("methodType", "COMPANY_DEEP");
        event.put("question", "深度研究");
        event.put("userId", userId);
        event.put("market", "A_SHARE");
        event.put("secid", "1.600519");
        event.put("stockName", "贵州茅台");
        event.put("status", "SUCCEEDED");
        event.put("reportMarkdown", "# 贵州茅台\n<script>alert(1)</script>\n营业收入 [a-1]");
        event.put("citations", List.of(Map.of("chunk_uid", "a-1")));
        event.put("agentTrace", Map.of(
                "mode", "MULTI_AGENT",
                "roles", List.of(Map.of(
                        "role", "financial", "status", "OK", "toolCalls", 2,
                        "citations", List.of("a-1"))),
                "arbitration", Map.of("supportedRoles", List.of("financial"))));
        event.put("groundingScore", 100.0);
        event.put("numericMismatch", 0);
        event.put("toolStepsUsed", 5);
        event.put("promptTokens", 10);
        event.put("completionTokens", 20);
        event.put("latencyMs", 300);
        return objectMapper.writeValueAsString(event);
    }
}
