package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.common.TraceMdcFilter;
import com.stockbuddy.core.controller.dto.BatchView;
import com.stockbuddy.core.controller.dto.StockTarget;
import com.stockbuddy.core.controller.dto.TaskItemView;
import com.stockbuddy.core.controller.dto.ValuationBatchRequest;
import com.stockbuddy.core.controller.dto.ValuationView;
import com.stockbuddy.core.domain.engine.ReferenceLadderEngine;
import com.stockbuddy.core.domain.entity.AiBatch;
import com.stockbuddy.core.domain.entity.AiOutboxEvent;
import com.stockbuddy.core.domain.entity.AiTaskItem;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.domain.mapper.AiBatchMapper;
import com.stockbuddy.core.domain.mapper.AiOutboxEventMapper;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
import com.stockbuddy.core.domain.mapper.AiValuationMapper;
import com.stockbuddy.core.governance.ConcurrencySlotManager;
import com.stockbuddy.core.governance.RedisLuaRateLimiter;
import com.stockbuddy.core.governance.SingleflightCoordinator;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ValuationService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final AiBatchMapper batchMapper;
    private final AiTaskItemMapper taskItemMapper;
    private final AiOutboxEventMapper outboxMapper;
    private final AiValuationMapper valuationMapper;
    private final PointLedgerService pointLedgerService;
    private final RedisLuaRateLimiter rateLimiter;
    private final ConcurrencySlotManager slotManager;
    private final SingleflightCoordinator singleflight;
    private final SseProgressBroker sseProgressBroker;
    private final ReferenceLadderService ladderService;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @Value("${stockbuddy.valuation.engine-version:v2.0.0}")
    private String engineVersion;

    @Value("${stockbuddy.governance.valuation-unit-points:1}")
    private int unitPoints;

    @Value("${stockbuddy.governance.max-concurrent-batches:3}")
    private int maxConcurrentBatches;

    @Value("${stockbuddy.governance.rate-limit-per-minute:30}")
    private int rateLimitPerMinute;

    @Value("${stockbuddy.kafka.dispatch-topic:stockbuddy.ai.task.dispatch}")
    private String dispatchTopic;

    @Value("${stockbuddy.valuation.deadline-ms:120000}")
    private long deadlineMs;

    public ValuationService(AiBatchMapper batchMapper, AiTaskItemMapper taskItemMapper,
                            AiOutboxEventMapper outboxMapper, AiValuationMapper valuationMapper,
                            PointLedgerService pointLedgerService,
                            RedisLuaRateLimiter rateLimiter, ConcurrencySlotManager slotManager,
                            SingleflightCoordinator singleflight, SseProgressBroker sseProgressBroker,
                            ReferenceLadderService ladderService,
                            StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.batchMapper = batchMapper;
        this.taskItemMapper = taskItemMapper;
        this.outboxMapper = outboxMapper;
        this.valuationMapper = valuationMapper;
        this.pointLedgerService = pointLedgerService;
        this.rateLimiter = rateLimiter;
        this.slotManager = slotManager;
        this.singleflight = singleflight;
        this.sseProgressBroker = sseProgressBroker;
        this.ladderService = ladderService;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public BatchView createBatch(Long userId, ValuationBatchRequest request) {
        if (request == null || request.stocks() == null || request.stocks().isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "估值标的不为空");
        }
        for (StockTarget target : request.stocks()) {
            MarketValidator.validate(target.market(), target.secid());
        }
        String valuationMode = request.normalizedValuationMode();
        if (!ValuationBatchRequest.QUICK.equals(valuationMode)
                && !ValuationBatchRequest.COMPREHENSIVE.equals(valuationMode)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "valuationMode 仅支持 QUICK 或 COMPREHENSIVE");
        }
        String evidenceMode = request.normalizedEvidenceMode();
        if (!ValuationBatchRequest.EVIDENCE_PIPELINE.equals(evidenceMode)
                && !ValuationBatchRequest.EVIDENCE_AGENT.equals(evidenceMode)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "evidenceMode 仅支持 PIPELINE 或 AGENT");
        }
        String rateKey = "sb2:rate:valuation:" + userId;
        if (!rateLimiter.tryAcquire(rateKey, rateLimitPerMinute, Duration.ofMinutes(1))) {
            throw new BusinessException(ErrorCode.RATE_LIMITED);
        }
        if (!slotManager.tryAcquire(userId, maxConcurrentBatches, Duration.ofMinutes(30))) {
            throw new BusinessException(ErrorCode.CONCURRENCY_EXCEEDED);
        }

        String batchId = UUID.randomUUID().toString();
        String traceId = currentTraceId();
        LocalDate asOf = LocalDate.now(ZONE);
        boolean byok = "BYOK".equalsIgnoreCase(request.aiSource());
        String aiSource = byok ? "BYOK" : "SITE";

        String modeKey = SingleflightCoordinator.modeKey(valuationMode, evidenceMode);
        List<Flight> flights = new ArrayList<>();
        registerRollbackHook(userId, flights, asOf);

        List<Decision> decisions = new ArrayList<>();
        for (StockTarget target : request.stocks()) {
            String subTaskId = "st-" + UUID.randomUUID();
            var cachedPayload = singleflight.getCachedValuation(
                    engineVersion, modeKey, target.market(), target.secid(), asOf);
            if (cachedPayload.isPresent()) {
                Long cachedValuationId = cloneCachedValuation(userId, batchId, target, cachedPayload.get());
                decisions.add(new Decision(target, subTaskId, "NONE", true, cachedValuationId));
            } else {
                SingleflightCoordinator.FlightDecision flight =
                        singleflight.acquireOrJoin(engineVersion, modeKey, target.market(), target.secid(), asOf,
                                subTaskId, Duration.ofMinutes(10));
                flights.add(new Flight(target.market(), target.secid(), modeKey, subTaskId, flight.role()));
                decisions.add(new Decision(target, subTaskId, flight.role().name(), false, null));
            }
        }

        long leaderCount = decisions.stream().filter(d -> "LEADER".equals(d.role())).count();
        int cacheHits = (int) decisions.stream().filter(Decision::cacheHit).count();
        int chargeablePoints = (int) leaderCount * unitPoints;
        StockTarget firstTarget = request.stocks().isEmpty() ? null : request.stocks().get(0);
        String firstStockName = firstTarget == null ? null : firstTarget.stockName();
        if (firstStockName != null && request.stocks().size() > 1) {
            firstStockName = firstStockName + " 等 " + request.stocks().size() + " 只";
        }
        PointLedgerService.LedgerContext chargeContext = new PointLedgerService.LedgerContext(
                "AI 估值", firstStockName,
                request.stocks().size() == 1 && firstTarget != null ? firstTarget.market() : null,
                request.stocks().size() == 1 && firstTarget != null ? firstTarget.secid() : null,
                null, batchId, "估值批次（" + request.stocks().size() + " 只）");
        int charged = pointLedgerService.charge(userId, chargeablePoints, batchId, "batch:" + batchId, byok,
                "BATCH_CHARGE", "AI 估值扣费 " + chargeablePoints + " 积分", chargeContext);

        boolean allCached = cacheHits == decisions.size();
        AiBatch batch = new AiBatch();
        batch.setBatchId(batchId);
        batch.setUserId(userId);
        batch.setBatchType("VALUATION");
        batch.setStatus(allCached ? "DONE" : "RUNNING");
        batch.setAiSource(aiSource);
        batch.setTraceId(traceId);
        batch.setValuationMode(valuationMode);
        batch.setTotalCount(decisions.size());
        batch.setSuccessCount(cacheHits);
        batch.setFailedCount(0);
        batch.setPointsCharged(charged);
        batch.setFinishedAt(allCached ? LocalDateTime.now() : null);
        batchMapper.insert(batch);

        List<TaskItemView> itemViews = new ArrayList<>(decisions.size());
        for (Decision decision : decisions) {
            AiTaskItem item = new AiTaskItem();
            item.setSubTaskId(decision.subTaskId());
            item.setBatchId(batchId);
            item.setUserId(userId);
            item.setWatchlistStockId(decision.target().watchlistStockId());
            item.setStockName(decision.target().stockName());
            item.setMarket(decision.target().market());
            item.setSecid(decision.target().secid());
            item.setSingleflightRole(decision.role());
            item.setValuationMode(valuationMode);
            item.setCacheHit(decision.cacheHit() ? 1 : 0);
            item.setDegraded(0);
            item.setRepairAttempts(0);
            item.setUnitPoints("LEADER".equals(decision.role()) ? unitPoints : 0);
            item.setRefunded(0);
            if (decision.cacheHit()) {
                item.setStatus("SUCCEEDED");
                item.setResultId(decision.cachedValuationId());
                item.setFinishedAt(LocalDateTime.now());
            } else {
                item.setStatus("PENDING");
            }
            taskItemMapper.insert(item);
            if ("LEADER".equals(decision.role())) {
                insertOutbox(batchId, traceId, decision, aiSource, userId, valuationMode, evidenceMode);
            }
            itemViews.add(toItemView(item));
        }

        registerAfterCommit(userId, batchId, allCached);
        return toBatchView(batch, itemViews);
    }

    public List<BatchView> listBatches(Long userId) {
        List<AiBatch> batches = batchMapper.selectList(new LambdaQueryWrapper<AiBatch>()
                .eq(AiBatch::getUserId, userId)
                .orderByDesc(AiBatch::getCreatedAt)
                .last("LIMIT 50"));
        return batches.stream().map(batch -> toBatchView(batch, itemsOf(batch.getBatchId()))).toList();
    }

    public BatchView getBatch(Long userId, String batchId) {
        AiBatch batch = loadOwned(userId, batchId);
        return toBatchView(batch, itemsOf(batchId));
    }

    @Transactional
    public void cancel(Long userId, String batchId) {
        AiBatch batch = loadOwned(userId, batchId);
        if (List.of("DONE", "CANCELLED", "ERROR").contains(batch.getStatus())) {
            throw new BusinessException(ErrorCode.CONFLICT, "批次已结束，无法取消");
        }
        batch.setStatus("CANCELLING");
        batchMapper.updateById(batch);
        taskItemMapper.cancelPending(batchId);
        Runnable sideEffects = () -> {
            redisTemplate.opsForValue().set("sb2:cancel:" + batchId, "1", Duration.ofHours(2));
            sseProgressBroker.publish(batchId, "batch-status", Map.of("batchId", batchId, "status", "CANCELLING"));
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sideEffects.run();
                }
            });
        } else {
            sideEffects.run();
        }
    }

    public void assertBatchOwner(Long userId, String batchId) {
        loadOwned(userId, batchId);
    }

    public List<ValuationView> listValuations(Long userId, String market, String secid) {
        MarketValidator.validate(market, secid);
        List<AiValuation> rows = valuationMapper.selectList(new LambdaQueryWrapper<AiValuation>()
                .eq(AiValuation::getUserId, userId)
                .eq(AiValuation::getMarket, market)
                .eq(AiValuation::getSecid, secid)
                .orderByDesc(AiValuation::getCreatedAt)
                .last("LIMIT 20"));
        return rows.stream().map(v -> {
            ReferenceLadderEngine.LadderResult ladder = ladderService.fromValuation(v, null);
            return new ValuationView(v.getId(), v.getMarket(), v.getSecid(),
                    v.getStockName(), v.getCurrency(), v.getWeightedValue(), v.getUncertainty(),
                    v.getStructureStatus(), v.getScenariosJson(), v.getCitationsJson(),
                    ladder.derivable() ? ladder.buyPrices() : List.of(),
                    ladder.derivable() ? ladder.sellPrices() : List.of(),
                    ladder.derivable() ? ladder.tickRule() : null,
                    v.getSanitizedHtml(), v.getCreatedAt(), v.getValuationMode(),
                    v.getDataAsOf(), v.getEngineVersion());
        }).toList();
    }

    /**
     * 公共估值命中缓存时，为当前用户复制一份只读归属记录，
     * 否则批次标记成功却查不到结果（结果卡空白）。缓存只存公共客观估值，不含私有档位。
     */
    private Long cloneCachedValuation(Long userId, String batchId, StockTarget target, String payloadJson) {
        try {
            JsonNode node = objectMapper.readTree(payloadJson);
            long valuationId = node.path("valuationId").asLong(0);
            if (valuationId <= 0) {
                return null;
            }
            AiValuation source = valuationMapper.selectById(valuationId);
            if (source == null) {
                return null;
            }
            AiValuation copy = new AiValuation();
            copy.setUserId(userId);
            copy.setBatchId(batchId);
            copy.setWatchlistStockId(target.watchlistStockId());
            copy.setMarket(target.market());
            copy.setSecid(target.secid());
            copy.setStockName(target.stockName());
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
            valuationMapper.insert(copy);
            return copy.getId();
        } catch (JsonProcessingException ex) {
            return null;
        }
    }

    private void insertOutbox(String batchId, String traceId, Decision decision, String aiSource,
                              Long userId, String valuationMode, String evidenceMode) {
        StockTarget target = decision.target();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("subTaskId", decision.subTaskId());
        payload.put("batchId", batchId);
        payload.put("userId", userId);
        payload.put("watchlistStockId", target.watchlistStockId());
        payload.put("stockName", target.stockName());
        payload.put("market", target.market());
        payload.put("secid", target.secid());
        payload.put("engineVersion", engineVersion);
        payload.put("aiSource", aiSource);
        payload.put("valuationMode", valuationMode);
        payload.put("evidenceMode", evidenceMode);
        payload.put("traceId", traceId);
        payload.put("unitPoints", unitPoints);
        payload.put("deadlineEpochMs", System.currentTimeMillis() + deadlineMs);
        try {
            AiOutboxEvent event = new AiOutboxEvent();
            event.setEventId(UUID.randomUUID().toString());
            event.setAggregateId(batchId);
            event.setTopic(dispatchTopic);
            event.setMessageKey(target.market() + ":" + target.secid());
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

    private void registerRollbackHook(Long userId, List<Flight> flights, LocalDate asOf) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != TransactionSynchronization.STATUS_COMMITTED) {
                    slotManager.release(userId);
                    for (Flight flight : flights) {
                        if (flight.role() == SingleflightCoordinator.Role.LEADER) {
                            singleflight.releaseLeaderIfOwner(engineVersion, flight.modeKey(),
                                    flight.market(), flight.secid(), asOf, flight.subTaskId());
                        } else {
                            singleflight.removeFollower(engineVersion, flight.modeKey(),
                                    flight.market(), flight.secid(), asOf, flight.subTaskId());
                        }
                    }
                }
            }
        });
    }

    private void registerAfterCommit(Long userId, String batchId, boolean done) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            publishCreated(batchId);
            if (done) {
                slotManager.release(userId);
            }
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                publishCreated(batchId);
                if (done) {
                    slotManager.release(userId);
                }
            }
        });
    }

    private void publishCreated(String batchId) {
        sseProgressBroker.publish(batchId, "batch-status", Map.of("batchId", batchId, "status", "RUNNING"));
    }

    private AiBatch loadOwned(Long userId, String batchId) {
        AiBatch batch = batchMapper.selectById(batchId);
        if (batch == null || !userId.equals(batch.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "批次不存在");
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
        return new BatchView(batch.getBatchId(), batch.getBatchType(), batch.getStatus(), batch.getAiSource(),
                batch.getTraceId(),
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

    private record Decision(StockTarget target, String subTaskId, String role, boolean cacheHit,
                            Long cachedValuationId) {
    }

    private record Flight(String market, String secid, String modeKey, String subTaskId,
                          SingleflightCoordinator.Role role) {
    }
}
