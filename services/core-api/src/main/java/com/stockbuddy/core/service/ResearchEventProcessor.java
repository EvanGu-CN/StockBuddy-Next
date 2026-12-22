package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.ReportTextSanitizer;
import com.stockbuddy.core.domain.entity.AiTaskItem;
import com.stockbuddy.core.domain.entity.ResearchReport;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
import com.stockbuddy.core.domain.mapper.ResearchReportMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Persists grounded research reports, marks the task item terminal and refunds failures.
 */
@Service
public class ResearchEventProcessor {

    private static final Logger log = LoggerFactory.getLogger(ResearchEventProcessor.class);
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "PARTIAL_DEGRADED", "FAILED", "CANCELLED");
    private static final DateTimeFormatter TITLE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final AiTaskItemMapper taskItemMapper;
    private final ResearchReportMapper reportMapper;
    private final HtmlSanitizerService sanitizer;
    private final PointLedgerService pointLedgerService;
    private final BatchProgressService batchProgressService;
    private final SseProgressBroker sseProgressBroker;
    private final ObjectMapper objectMapper;
    private final AiMetricsService metricsService;

    public ResearchEventProcessor(AiTaskItemMapper taskItemMapper, ResearchReportMapper reportMapper,
                                  HtmlSanitizerService sanitizer, PointLedgerService pointLedgerService,
                                  BatchProgressService batchProgressService,
                                  SseProgressBroker sseProgressBroker, ObjectMapper objectMapper,
                                  AiMetricsService metricsService) {
        this.taskItemMapper = taskItemMapper;
        this.reportMapper = reportMapper;
        this.sanitizer = sanitizer;
        this.pointLedgerService = pointLedgerService;
        this.batchProgressService = batchProgressService;
        this.sseProgressBroker = sseProgressBroker;
        this.objectMapper = objectMapper;
        this.metricsService = metricsService;
    }

    @Transactional
    public void process(String payloadJson) {
        JsonNode root;
        try {
            root = objectMapper.readTree(payloadJson);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("invalid research event json", ex);
        }
        String subTaskId = root.path("subTaskId").asText("");
        if (subTaskId.isBlank()) {
            return;
        }
        AiTaskItem item = taskItemMapper.selectOne(new LambdaQueryWrapper<AiTaskItem>()
                .eq(AiTaskItem::getSubTaskId, subTaskId).last("limit 1"));
        if (item == null || TERMINAL.contains(item.getStatus())) {
            return; // idempotent duplicate
        }

        String status = root.path("status").asText("FAILED");
        if ("CANCELLED".equals(status)) {
            markItem(item, "CANCELLED", "TASK_CANCELLED", null, root);
            refund(item);
        } else if ("SUCCEEDED".equals(status) || "PARTIAL_DEGRADED".equals(status)) {
            ResearchReport report = buildReport(item, root);
            reportMapper.insert(report);
            boolean degraded = "PARTIAL_DEGRADED".equals(status);
            markItem(item, degraded ? "PARTIAL_DEGRADED" : "SUCCEEDED",
                    degraded ? root.path("errorCode").asText("RESEARCH_DEGRADED") : null,
                    report.getId(), root);
            if (degraded && "EVIDENCE_INSUFFICIENT".equals(root.path("errorCode").asText())) {
                refund(item);
            }
        } else {
            markItem(item, "FAILED", root.path("errorCode").asText("RESEARCH_FAILED"), null, root);
            refund(item);
        }
        publishProgress(item);
        batchProgressService.finalizeBatch(item.getBatchId());
        metricsService.outcome("research", item.getStatus());
        metricsService.llmTokens("research", root.path("promptTokens").asLong(0),
                root.path("completionTokens").asLong(0));
        metricsService.taskLatency("research", item.getStatus(), root.path("latencyMs").asLong(0));
        metricsService.evidence("research", root.path("evidenceReport"));
    }

    private ResearchReport buildReport(AiTaskItem item, JsonNode root) {
        ResearchReport report = new ResearchReport();
        report.setUserId(item.getUserId());
        report.setBatchId(item.getBatchId());
        String methodType = root.path("methodType").asText("COMPANY_DEEP");
        report.setMethodType(methodType);
        report.setSourceType("DEEP_RESEARCH");
        report.setMarket(item.getMarket());
        report.setSecid(item.getSecid());
        String stockName = root.path("stockName").asText("");
        if (stockName.isBlank()) {
            stockName = item.getStockName() == null ? item.getSecid() : item.getStockName();
        }
        LocalDateTime createdAt = LocalDateTime.now();
        report.setCreatedAt(createdAt);
        report.setTitle(truncate(stockName + " " + methodLabel(methodType) + " · "
                + TITLE_TIME.format(createdAt), 240));
        String question = root.path("question").asText("");
        report.setQuestionText(question.isBlank() ? null : truncate(question, 498));
        report.setToolStepsUsed(root.path("toolStepsUsed").asInt(0));
        JsonNode citations = root.path("citations");
        report.setCitationsJson(citations.isMissingNode() ? null : citations.toString());
        JsonNode agentTrace = root.path("agentTrace");
        report.setAgentTraceJson(agentTrace.isMissingNode() || agentTrace.isNull()
                ? null : agentTrace.toString());
        report.setGroundingScore(BigDecimal.valueOf(root.path("groundingScore").asDouble(0.0))
                .setScale(2, RoundingMode.HALF_UP));
        report.setNumericMismatch(root.path("numericMismatch").asInt(0));
        String markdown = root.path("reportMarkdown").asText("");
        report.setSummary(extractSummary(markdown, question));
        report.setReportMarkdown(markdown);
        report.setSanitizedHtml(sanitizer.sanitize(ReportTextSanitizer.exportMarkdown(markdown,
                citations.isMissingNode() ? null : citations.toString())));
        return report;
    }

    private String methodLabel(String methodType) {
        return switch (methodType == null ? "" : methodType) {
            case "TEAM_MULTI_AGENT" -> "多角色协作深度研报（3+1）";
            case "TEAM_FOUR_VIEW" -> "四视角投研报告";
            case "ASK_DYP" -> "问段永平研究纪要";
            default -> "深度投研报告";
        };
    }

    private String extractSummary(String markdown, String fallbackQuestion) {
        if (markdown != null && !markdown.isBlank()) {
            StringBuilder sb = new StringBuilder();
            for (String rawLine : markdown.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(">")
                        || line.startsWith("**研究问题**")) {
                    continue;
                }
                String clean = line.replaceAll("^[-*]\\s+", "")
                        .replaceAll("\\*\\*([^*]+)\\*\\*", "$1")
                        .replaceAll("\\s+", " ")
                        .trim();
                if (clean.isEmpty()) {
                    continue;
                }
                if (!sb.isEmpty()) {
                    sb.append(' ');
                }
                sb.append(clean);
                if (sb.length() >= 180) {
                    break;
                }
            }
            if (!sb.isEmpty()) {
                return truncate(ReportTextSanitizer.cleanSummary(sb.toString()), 200);
            }
        }
        return (fallbackQuestion == null || fallbackQuestion.isBlank())
                ? null : truncate(fallbackQuestion.trim(), 200);
    }

    private void markItem(AiTaskItem item, String status, String errorCode, Long resultId, JsonNode root) {
        item.setStatus(status);
        item.setFinishedAt(LocalDateTime.now());
        item.setResultId(resultId);
        item.setDegraded("PARTIAL_DEGRADED".equals(status) ? 1 : 0);
        item.setErrorCode(errorCode);
        if (root != null) {
            if (root.hasNonNull("modelUsed") && !root.path("modelUsed").asText().isBlank()) {
                item.setModelUsed(root.path("modelUsed").asText());
            }
            if (root.hasNonNull("promptTokens")) {
                item.setPromptTokens(root.path("promptTokens").asInt());
            }
            if (root.hasNonNull("completionTokens")) {
                item.setCompletionTokens(root.path("completionTokens").asInt());
            }
            if (root.hasNonNull("latencyMs")) {
                item.setLatencyMs(root.path("latencyMs").asInt());
            }
            if (root.hasNonNull("errorMessage")) {
                item.setErrorMessage(truncate(root.path("errorMessage").asText(), 480));
            }
        }
        taskItemMapper.updateById(item);
    }

    private void refund(AiTaskItem item) {
        if (item.getUnitPoints() != null && item.getUnitPoints() > 0) {
            PointLedgerService.LedgerContext context = new PointLedgerService.LedgerContext(
                    "深度研报", item.getStockName(), item.getMarket(), item.getSecid(),
                    null, item.getBatchId(), "任务失败或取消退款");
            boolean refunded = pointLedgerService.refundItemIdempotently(item.getUserId(), item.getId(),
                    item.getUnitPoints(), "refund:item:" + item.getId(), null, context);
            if (refunded) {
                metricsService.refund("research", item.getUnitPoints());
            }
        }
    }

    private void publishProgress(AiTaskItem item) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("subTaskId", item.getSubTaskId());
        payload.put("status", item.getStatus());
        if (item.getErrorCode() != null) {
            payload.put("errorCode", item.getErrorCode());
        }
        sseProgressBroker.publish(item.getBatchId(), "task-progress", payload);
    }

    private String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() > max ? value.substring(0, max) : value;
    }
}
