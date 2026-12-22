package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.domain.engine.ValuationContractValidator;
import com.stockbuddy.core.domain.entity.AiTaskItem;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
import com.stockbuddy.core.domain.mapper.AiValuationMapper;
import com.stockbuddy.core.governance.SingleflightCoordinator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Consumes ai-engine result events, validates the contract deterministically, stores
 * the valuation, triggers idempotent refunds and fans out singleflight followers.
 */
@Service
public class ValuationEventProcessor {

    private static final Logger log = LoggerFactory.getLogger(ValuationEventProcessor.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "PARTIAL_DEGRADED", "FAILED", "CANCELLED");

    private final AiTaskItemMapper taskItemMapper;
    private final AiValuationMapper valuationMapper;
    private final ValuationContractValidator validator;
    private final HtmlSanitizerService sanitizer;
    private final PointLedgerService pointLedgerService;
    private final SingleflightCoordinator singleflight;
    private final BatchProgressService batchProgressService;
    private final SseProgressBroker sseProgressBroker;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AiMetricsService metricsService;

    @Value("${stockbuddy.valuation.engine-version:v2.0.0}")
    private String engineVersion;

    public ValuationEventProcessor(AiTaskItemMapper taskItemMapper, AiValuationMapper valuationMapper,
                                   ValuationContractValidator validator, HtmlSanitizerService sanitizer,
                                   PointLedgerService pointLedgerService, SingleflightCoordinator singleflight,
                                   BatchProgressService batchProgressService, SseProgressBroker sseProgressBroker,
                                   StringRedisTemplate redisTemplate, ObjectMapper objectMapper,
                                   AiMetricsService metricsService) {
        this.taskItemMapper = taskItemMapper;
        this.valuationMapper = valuationMapper;
        this.validator = validator;
        this.sanitizer = sanitizer;
        this.pointLedgerService = pointLedgerService;
        this.singleflight = singleflight;
        this.batchProgressService = batchProgressService;
        this.sseProgressBroker = sseProgressBroker;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.metricsService = metricsService;
    }

    @Transactional
    public void process(String payloadJson) {
        JsonNode root;
        try {
            root = objectMapper.readTree(payloadJson);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("invalid valuation event json", ex);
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

        String eventStatus = root.path("status").asText("FAILED");
        boolean cancelRequested = "CANCELLED".equals(eventStatus)
                || Boolean.TRUE.equals(redisTemplate.hasKey("sb2:cancel:" + item.getBatchId()));

        String modeKey = SingleflightCoordinator.modeKey(
                item.getValuationMode(), root.path("evidenceMode").asText("PIPELINE"));
        LocalDate flightDate = item.getCreatedAt() != null
                ? item.getCreatedAt().toLocalDate()
                : LocalDate.now(ZONE);

        if (cancelRequested) {
            handleCancelled(item, root, modeKey, flightDate);
        } else if ("SUCCEEDED".equals(eventStatus)) {
            handleSuccess(item, root, modeKey, flightDate);
        } else if ("PARTIAL_DEGRADED".equals(eventStatus)) {
            handleDegraded(item, root, "STAGE2_PARSE_FAILED", modeKey, flightDate);
        } else {
            handleFailure(item, root, modeKey, flightDate);
        }
        batchProgressService.finalizeBatch(item.getBatchId());
        metricsService.outcome("valuation", item.getStatus());
        metricsService.llmTokens("valuation", root.path("promptTokens").asLong(0),
                root.path("completionTokens").asLong(0));
        metricsService.taskLatency("valuation", item.getStatus(), root.path("latencyMs").asLong(0));
        metricsService.evidence("valuation", root.path("evidenceReport"));
    }

    private void handleSuccess(AiTaskItem item, JsonNode root, String modeKey, LocalDate flightDate) {
        JsonNode valuation = root.path("valuation");
        if (!valuation.isObject()) {
            handleDegraded(item, root, "STAGE2_PARSE_FAILED", modeKey, flightDate);
            return;
        }
        String expectedCurrency = MarketValidator.currencyOf(item.getMarket());
        ValuationContractValidator.ContractValidationResult result =
                validator.validate(valuation.toString(), expectedCurrency);
        if (!result.valid()) {
            log.warn("contract validation failed for {}: {}", item.getSubTaskId(), result.errors());
            handleDegraded(item, root, "CONTRACT_VALIDATION_FAILED", modeKey, flightDate);
            return;
        }
        AiValuation stored = buildValuation(item, root, valuation, result, false);
        valuationMapper.insert(stored);
        markItem(item, "SUCCEEDED", root, stored.getId(), 0, null);
        publishProgress(item);

        if ("LEADER".equals(item.getSingleflightRole())) {
            cacheAndFanOut(item, stored, modeKey, flightDate);
        }
    }

    private void handleDegraded(AiTaskItem item, JsonNode root, String errorCode,
                                String modeKey, LocalDate flightDate) {
        AiValuation stored = buildValuation(item, root, root.path("valuation"), null, true);
        valuationMapper.insert(stored);
        markItem(item, "PARTIAL_DEGRADED", root, stored.getId(), 1, errorCode);
        publishProgress(item);
        failFollowers(item, errorCode, modeKey, flightDate);
    }

    private void handleFailure(AiTaskItem item, JsonNode root, String modeKey, LocalDate flightDate) {
        markItem(item, "FAILED", root, null, 0, null);
        publishProgress(item);
        refund(item);
        failFollowers(item, item.getErrorCode(), modeKey, flightDate);
    }

    private void handleCancelled(AiTaskItem item, JsonNode root, String modeKey, LocalDate flightDate) {
        markItem(item, "CANCELLED", root, null, 0, "TASK_CANCELLED");
        publishProgress(item);
        refund(item);
        failFollowers(item, "TASK_CANCELLED", modeKey, flightDate);
    }

    /**
     * Leader 失败/降级/取消时必须释放抢占的锁，并把等待中的 follower 明确置为 FAILED，
     * 否则 follower 会一直停在 PENDING，直到 leader 锁 10 分钟过期。
     */
    private void failFollowers(AiTaskItem leader, String errorCode, String modeKey, LocalDate flightDate) {
        if (!"LEADER".equals(leader.getSingleflightRole())) {
            return;
        }
        List<String> followers = singleflight.releaseAndPopFollowers(engineVersion, modeKey,
                leader.getMarket(), leader.getSecid(), flightDate);
        for (String followerSubTaskId : followers) {
            AiTaskItem follower = taskItemMapper.selectOne(new LambdaQueryWrapper<AiTaskItem>()
                    .eq(AiTaskItem::getSubTaskId, followerSubTaskId).last("limit 1"));
            if (follower == null || TERMINAL.contains(follower.getStatus())) {
                continue;
            }
            markItem(follower, "FAILED", null, null, 0, errorCode);
            refund(follower);
            publishProgress(follower);
            batchProgressService.finalizeBatch(follower.getBatchId());
        }
    }

    private void cacheAndFanOut(AiTaskItem leader, AiValuation stored, String modeKey, LocalDate flightDate) {
        try {
            String cachePayload = objectMapper.writeValueAsString(Map.of(
                    "valuationId", stored.getId(),
                    "weightedValue", stored.getWeightedValue(),
                    "currency", stored.getCurrency()));
            singleflight.putCachedValuation(engineVersion, modeKey, leader.getMarket(), leader.getSecid(),
                    flightDate, cachePayload, Duration.ofHours(24));
        } catch (JsonProcessingException ex) {
            log.warn("failed to cache valuation {}: {}", stored.getId(), ex.getMessage());
        }
        List<String> followers = singleflight.releaseAndPopFollowers(engineVersion, modeKey, leader.getMarket(),
                leader.getSecid(), flightDate);
        for (String followerSubTaskId : followers) {
            AiTaskItem follower = taskItemMapper.selectOne(new LambdaQueryWrapper<AiTaskItem>()
                    .eq(AiTaskItem::getSubTaskId, followerSubTaskId).last("limit 1"));
            if (follower == null || TERMINAL.contains(follower.getStatus())) {
                continue;
            }
            AiValuation cloned = cloneForFollower(follower, stored);
            valuationMapper.insert(cloned);
            follower.setCacheHit(1);
            markItem(follower, "SUCCEEDED", null, cloned.getId(), 0, null);
            publishProgress(follower);
            batchProgressService.finalizeBatch(follower.getBatchId());
        }
    }

    private AiValuation cloneForFollower(AiTaskItem follower, AiValuation source) {
        AiValuation copy = new AiValuation();
        copy.setUserId(follower.getUserId());
        copy.setBatchId(follower.getBatchId());
        copy.setWatchlistStockId(follower.getWatchlistStockId());
        copy.setMarket(follower.getMarket());
        copy.setSecid(follower.getSecid());
        copy.setStockName(follower.getStockName());
        copy.setCurrency(source.getCurrency());
        copy.setEngineVersion(source.getEngineVersion());
        copy.setDataAsOf(source.getDataAsOf());
        copy.setWeightedValue(source.getWeightedValue());
        copy.setUncertainty(source.getUncertainty());
        copy.setQualityFlags(source.getQualityFlags());
        copy.setScenariosJson(source.getScenariosJson());
        copy.setCitationsJson(source.getCitationsJson());
        copy.setFullReportMd(source.getFullReportMd());
        copy.setSanitizedHtml(source.getSanitizedHtml());
        copy.setStructureStatus(source.getStructureStatus());
        copy.setValuationMode(source.getValuationMode());
        copy.setCreatedAt(LocalDateTime.now());
        return copy;
    }

    private AiValuation buildValuation(AiTaskItem item, JsonNode root, JsonNode valuation,
                                       ValuationContractValidator.ContractValidationResult result,
                                       boolean degraded) {
        AiValuation entity = new AiValuation();
        entity.setUserId(item.getUserId());
        entity.setBatchId(item.getBatchId());
        entity.setWatchlistStockId(item.getWatchlistStockId());
        entity.setMarket(item.getMarket());
        entity.setSecid(item.getSecid());
        entity.setStockName(item.getStockName());
        entity.setCurrency(MarketValidator.currencyOf(item.getMarket()));
        entity.setEngineVersion(root.path("engineVersion").asText(engineVersion));
        entity.setDataAsOf(parseDate(valuation.path("data_as_of")));
        if (!degraded && result != null) {
            entity.setWeightedValue(result.weightedValue());
            entity.setUncertainty(result.uncertainty());
            JsonNode qualityFlags = valuation.path("quality_flags");
            if (qualityFlags.isArray() && !qualityFlags.isEmpty()) {
                entity.setQualityFlags(qualityFlags.toString());
            }
            JsonNode scenarios = valuation.path("scenarios");
            entity.setScenariosJson(scenarios.isMissingNode() ? null : scenarios.toString());
            entity.setStructureStatus("OK");
        } else {
            entity.setStructureStatus("DEGRADED_TEXT_ONLY");
        }
        entity.setValuationMode(item.getValuationMode() == null ? "COMPREHENSIVE" : item.getValuationMode());
        JsonNode citations = root.path("citations");
        entity.setCitationsJson(citations.isMissingNode() ? null : citations.toString());
        String fullReport = root.path("fullReportMd").asText("");
        entity.setFullReportMd(fullReport);
        entity.setSanitizedHtml(sanitizer.sanitize(fullReport));
        return entity;
    }

    private void markItem(AiTaskItem item, String status, JsonNode root, Long resultId,
                          int degraded, String errorCode) {
        item.setStatus(status);
        item.setFinishedAt(LocalDateTime.now());
        item.setDegraded(degraded);
        item.setResultId(resultId);
        String resolvedError = errorCode;
        if (root != null) {
            if (root.hasNonNull("modelUsed")) {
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
            if (root.hasNonNull("repairAttempts")) {
                item.setRepairAttempts(root.path("repairAttempts").asInt());
            }
            if (resolvedError == null && root.hasNonNull("errorCode")) {
                resolvedError = root.path("errorCode").asText();
            }
            if (root.hasNonNull("errorMessage")) {
                item.setErrorMessage(truncate(root.path("errorMessage").asText()));
            }
            JsonNode evidenceReport = root.path("evidenceReport");
            if (evidenceReport.isObject()) {
                // 拒答没有 ai_valuations 行，证据归因只能落在子任务上（O-02）
                item.setEvidenceReportJson(evidenceReport.toString());
            }
        }
        item.setErrorCode(resolvedError);
        taskItemMapper.updateById(item);
    }

    private void refund(AiTaskItem item) {
        if (item.getUnitPoints() != null && item.getUnitPoints() > 0) {
            PointLedgerService.LedgerContext context = new PointLedgerService.LedgerContext(
                    "AI 估值", item.getStockName(), item.getMarket(), item.getSecid(),
                    null, item.getBatchId(), "任务失败或取消退款");
            boolean refunded = pointLedgerService.refundItemIdempotently(item.getUserId(), item.getId(),
                    item.getUnitPoints(), "refund:item:" + item.getId(), null, context);
            if (refunded) {
                metricsService.refund("valuation", item.getUnitPoints());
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

    private LocalDate parseDate(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        try {
            return LocalDate.parse(node.asText());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private String truncate(String value) {
        return value.length() > 480 ? value.substring(0, 480) : value;
    }
}
