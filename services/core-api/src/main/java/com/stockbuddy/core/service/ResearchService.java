package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.common.TraceMdcFilter;
import com.stockbuddy.core.controller.dto.BatchView;
import com.stockbuddy.core.controller.dto.ResearchReportView;
import com.stockbuddy.core.controller.dto.ResearchRunDetail;
import com.stockbuddy.core.controller.dto.ResearchRunRequest;
import com.stockbuddy.core.controller.dto.TaskItemView;
import com.stockbuddy.core.domain.entity.AiBatch;
import com.stockbuddy.core.domain.entity.AiOutboxEvent;
import com.stockbuddy.core.domain.entity.AiTaskItem;
import com.stockbuddy.core.domain.entity.ResearchReport;
import com.stockbuddy.core.domain.mapper.AiBatchMapper;
import com.stockbuddy.core.domain.mapper.AiOutboxEventMapper;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
import com.stockbuddy.core.domain.mapper.ResearchReportMapper;
import com.stockbuddy.core.governance.ConcurrencySlotManager;
import com.stockbuddy.core.governance.RedisLuaRateLimiter;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Controlled research orchestration: user-scoped batches, point charging, outbox dispatch
 * and grounded report retrieval. Research never mutates watchlist price levels.
 */
@Service
public class ResearchService {

    private static final Set<String> METHOD_TYPES = Set.of(
            "COMPANY_DEEP", "ASK_DYP", "TEAM_FOUR_VIEW", "TEAM_MULTI_AGENT");
    private static final Set<String> FINISHED = Set.of("DONE", "CANCELLED", "ERROR");

    private final AiBatchMapper batchMapper;
    private final AiTaskItemMapper taskItemMapper;
    private final AiOutboxEventMapper outboxMapper;
    private final ResearchReportMapper reportMapper;
    private final PointLedgerService pointLedgerService;
    private final RedisLuaRateLimiter rateLimiter;
    private final ConcurrencySlotManager slotManager;
    private final SseProgressBroker sseProgressBroker;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @Value("${stockbuddy.valuation.engine-version:v2.0.0}")
    private String engineVersion;

    @Value("${stockbuddy.governance.research-unit-points:1}")
    private int unitPoints;

    @Value("${stockbuddy.governance.max-concurrent-batches:3}")
    private int maxConcurrentBatches;

    @Value("${stockbuddy.governance.rate-limit-per-minute:30}")
    private int rateLimitPerMinute;

    @Value("${stockbuddy.kafka.dispatch-topic:stockbuddy.ai.task.dispatch}")
    private String dispatchTopic;

    @Value("${stockbuddy.research.deadline-ms:180000}")
    private long deadlineMs;

    public ResearchService(AiBatchMapper batchMapper, AiTaskItemMapper taskItemMapper,
                           AiOutboxEventMapper outboxMapper, ResearchReportMapper reportMapper,
                           PointLedgerService pointLedgerService, RedisLuaRateLimiter rateLimiter,
                           ConcurrencySlotManager slotManager, SseProgressBroker sseProgressBroker,
                           StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.batchMapper = batchMapper;
        this.taskItemMapper = taskItemMapper;
        this.outboxMapper = outboxMapper;
        this.reportMapper = reportMapper;
        this.pointLedgerService = pointLedgerService;
        this.rateLimiter = rateLimiter;
        this.slotManager = slotManager;
        this.sseProgressBroker = sseProgressBroker;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public BatchView create(Long userId, ResearchRunRequest request) {
        String methodType = request.methodType() == null ? "" : request.methodType().toUpperCase();
        if (!METHOD_TYPES.contains(methodType)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "methodType 仅支持 COMPANY_DEEP / TEAM_FOUR_VIEW / TEAM_MULTI_AGENT / ASK_DYP");
        }
        MarketValidator.validate(request.market(), request.secid());
        String question = request.question() == null ? "" : request.question().trim();
        if ("ASK_DYP".equals(methodType) && question.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "问投研模式必须提供 question");
        }
        if (question.length() > 500) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "question 不得超过 500 字");
        }
        if (!rateLimiter.tryAcquire("sb2:rate:research:" + userId, rateLimitPerMinute, Duration.ofMinutes(1))) {
            throw new BusinessException(ErrorCode.RATE_LIMITED);
        }
        if (!slotManager.tryAcquire(userId, maxConcurrentBatches, Duration.ofMinutes(30))) {
            throw new BusinessException(ErrorCode.CONCURRENCY_EXCEEDED);
        }
        registerRollbackHook(userId);

        String batchId = UUID.randomUUID().toString();
        String subTaskId = "st-" + UUID.randomUUID();
        String traceId = currentTraceId();
        boolean byok = "BYOK".equalsIgnoreCase(request.aiSource());
        String aiSource = byok ? "BYOK" : "SITE";
        String title = question.isBlank() ? "深度研报" : (question.length() > 80 ? question.substring(0, 80) : question);
        PointLedgerService.LedgerContext chargeContext = new PointLedgerService.LedgerContext(
                "深度研报", request.stockName(), request.market(), request.secid(), null, batchId, title);
        int charged = pointLedgerService.charge(
                userId, unitPoints, batchId, "batch:" + batchId, byok,
                "BATCH_CHARGE", "深度研报扣费 " + unitPoints + " 积分", chargeContext);

        AiBatch batch = new AiBatch();
        batch.setBatchId(batchId);
        batch.setUserId(userId);
        batch.setBatchType("RESEARCH");
        batch.setStatus("RUNNING");
        batch.setAiSource(aiSource);
        batch.setTraceId(traceId);
        batch.setTotalCount(1);
        batch.setSuccessCount(0);
        batch.setFailedCount(0);
        batch.setPointsCharged(charged);
        batchMapper.insert(batch);

        AiTaskItem item = new AiTaskItem();
        item.setSubTaskId(subTaskId);
        item.setBatchId(batchId);
        item.setUserId(userId);
        item.setStockName(request.stockName());
        item.setMarket(request.market());
        item.setSecid(request.secid());
        item.setStatus("PENDING");
        item.setSingleflightRole("NONE");
        item.setCacheHit(0);
        item.setDegraded(0);
        item.setRepairAttempts(0);
        item.setUnitPoints(charged);
        item.setRefunded(0);
        taskItemMapper.insert(item);

        insertOutbox(batchId, subTaskId, traceId, userId, request, methodType, question, aiSource, charged);

        registerAfterCommit(batchId);
        return toBatchView(batch, List.of(toItemView(item)));
    }

    public List<BatchView> listRuns(Long userId) {
        return batchMapper.selectList(new LambdaQueryWrapper<AiBatch>()
                        .eq(AiBatch::getUserId, userId)
                        .eq(AiBatch::getBatchType, "RESEARCH")
                        .orderByDesc(AiBatch::getCreatedAt)
                        .last("LIMIT 50"))
                .stream()
                .map(batch -> toBatchView(batch, itemsOf(batch.getBatchId())))
                .toList();
    }

    public ResearchRunDetail getRun(Long userId, String batchId) {
        AiBatch batch = loadOwnedResearch(userId, batchId);
        List<ResearchReportView> reports = reportMapper.selectList(
                        new LambdaQueryWrapper<ResearchReport>()
                                .eq(ResearchReport::getBatchId, batchId)
                                .orderByAsc(ResearchReport::getId))
                .stream().map(ResearchReportView::from).toList();
        return new ResearchRunDetail(toBatchView(batch, itemsOf(batchId)), reports);
    }

    @Transactional
    public void cancel(Long userId, String batchId) {
        AiBatch batch = loadOwnedResearch(userId, batchId);
        if (FINISHED.contains(batch.getStatus())) {
            throw new BusinessException(ErrorCode.CONFLICT, "研究批次已结束，无法取消");
        }
        batch.setStatus("CANCELLING");
        batchMapper.updateById(batch);
        redisTemplate.opsForValue().set("sb2:cancel:" + batchId, "1", Duration.ofHours(2));
        taskItemMapper.cancelPending(batchId);
        sseProgressBroker.publish(batchId, "batch-status", Map.of("batchId", batchId, "status", "CANCELLING"));
    }

    public void assertRunOwner(Long userId, String batchId) {
        loadOwnedResearch(userId, batchId);
    }

    private void insertOutbox(String batchId, String subTaskId, String traceId, Long userId,
                              ResearchRunRequest request, String methodType, String question,
                              String aiSource, int charged) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("subTaskId", subTaskId);
        payload.put("batchId", batchId);
        payload.put("batchType", "RESEARCH");
        payload.put("methodType", methodType);
        payload.put("question", question);
        payload.put("userId", userId);
        payload.put("stockName", request.stockName());
        payload.put("market", request.market());
        payload.put("secid", request.secid());
        payload.put("engineVersion", engineVersion);
        payload.put("aiSource", aiSource);
        payload.put("traceId", traceId);
        payload.put("unitPoints", charged);
        payload.put("deadlineEpochMs", System.currentTimeMillis() + deadlineMs);
        try {
            AiOutboxEvent event = new AiOutboxEvent();
            event.setEventId(UUID.randomUUID().toString());
            event.setAggregateId(batchId);
            event.setTopic(dispatchTopic);
            event.setMessageKey(request.market() + ":" + request.secid());
            event.setTraceId(traceId);
            event.setPayloadJson(objectMapper.writeValueAsString(payload));
            event.setStatus("NEW");
            event.setRetryCount(0);
            event.setNextRetryAt(LocalDateTime.now());
            outboxMapper.insert(event);
        } catch (JsonProcessingException ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "派发消息序列化失败");
        }
    }

    private void registerRollbackHook(Long userId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != TransactionSynchronization.STATUS_COMMITTED) {
                    slotManager.release(userId);
                }
            }
        });
    }

    private void registerAfterCommit(String batchId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            sseProgressBroker.publish(batchId, "batch-status",
                    Map.of("batchId", batchId, "status", "RUNNING"));
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                sseProgressBroker.publish(batchId, "batch-status",
                        Map.of("batchId", batchId, "status", "RUNNING"));
            }
        });
    }

    private AiBatch loadOwnedResearch(Long userId, String batchId) {
        AiBatch batch = batchMapper.selectById(batchId);
        if (batch == null || !userId.equals(batch.getUserId())
                || !"RESEARCH".equals(batch.getBatchType())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "研究批次不存在");
        }
        return batch;
    }

    private List<TaskItemView> itemsOf(String batchId) {
        return taskItemMapper.selectList(new LambdaQueryWrapper<AiTaskItem>()
                        .eq(AiTaskItem::getBatchId, batchId)
                        .orderByAsc(AiTaskItem::getId))
                .stream().map(this::toItemView).toList();
    }

    private TaskItemView toItemView(AiTaskItem item) {
        return new TaskItemView(item.getId(), item.getSubTaskId(), item.getWatchlistStockId(),
                item.getStockName(), item.getMarket(), item.getSecid(), item.getStatus(),
                item.getSingleflightRole(), item.getCacheHit() != null && item.getCacheHit() == 1,
                item.getErrorCode(), item.getErrorMessage(), item.getValuationMode(),
                item.getDegraded() != null && item.getDegraded() == 1, item.getModelUsed(),
                item.getRepairAttempts(), item.getPromptTokens(), item.getCompletionTokens(),
                item.getLatencyMs(), item.getUnitPoints() == null ? 0 : item.getUnitPoints(),
                item.getRefunded() != null && item.getRefunded() == 1, item.getResultId(),
                item.getFinishedAt(), item.getEvidenceReportJson());
    }

    private BatchView toBatchView(AiBatch batch, List<TaskItemView> items) {
        return new BatchView(batch.getBatchId(), batch.getBatchType(), batch.getStatus(),
                batch.getAiSource(), batch.getTraceId(),
                batch.getTotalCount() == null ? 0 : batch.getTotalCount(),
                batch.getSuccessCount() == null ? 0 : batch.getSuccessCount(),
                batch.getFailedCount() == null ? 0 : batch.getFailedCount(),
                batch.getPointsCharged() == null ? 0 : batch.getPointsCharged(),
                batch.getCreatedAt(), batch.getFinishedAt(), items);
    }

    private String currentTraceId() {
        String traceId = MDC.get(TraceMdcFilter.TRACE_ID);
        return traceId == null ? UUID.randomUUID().toString().replace("-", "") : traceId;
    }
}
