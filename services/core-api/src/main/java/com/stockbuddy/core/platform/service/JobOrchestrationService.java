package com.stockbuddy.core.platform.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.TraceMdcFilter;
import com.stockbuddy.core.domain.entity.AiJob;
import com.stockbuddy.core.domain.entity.AiJobStep;
import com.stockbuddy.core.domain.entity.AiOutboxEvent;
import com.stockbuddy.core.domain.mapper.AiJobMapper;
import com.stockbuddy.core.domain.mapper.AiJobStepMapper;
import com.stockbuddy.core.domain.mapper.AiOutboxEventMapper;
import com.stockbuddy.core.governance.ConcurrencySlotManager;
import com.stockbuddy.core.governance.RedisLuaRateLimiter;
import com.stockbuddy.core.platform.domain.JobStepView;
import com.stockbuddy.core.platform.domain.JobView;
import com.stockbuddy.core.service.PointLedgerService;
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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Creates and cancels {@code ai_jobs} (H-05, design doc §4.4).
 *
 * <p>The create path is one MySQL transaction: rate limit → concurrency slot → point charge
 * ({@code JOB_CHARGE}) → insert job → insert outbox event. A rollback releases the slot.
 * Cancelling a QUEUED job finalizes it immediately; a RUNNING job is CASed to
 * {@code CANCELLING} and the worker is told through Redis.
 */
@Service
public class JobOrchestrationService {

    public static final Set<String> JOB_TYPES = Set.of(
            "OVERVIEW_DIGEST", "HOLDING_HEALTH", "DISCOVERY_SCOPE", "DISCOVERY_RUN", "RESEARCH_RUN");

    private static final Set<String> TERMINAL =
            Set.of("CANCELLED", "DONE", "PARTIAL", "ERROR");

    private final AiJobMapper jobMapper;
    private final AiJobStepMapper stepMapper;
    private final AiOutboxEventMapper outboxMapper;
    private final PointLedgerService pointLedgerService;
    private final RedisLuaRateLimiter rateLimiter;
    private final ConcurrencySlotManager slotManager;
    private final JobFinalizeService finalizeService;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @Value("${stockbuddy.jobs.max-concurrent:2}")
    private int maxConcurrentJobs;

    @Value("${stockbuddy.governance.rate-limit-per-minute:30}")
    private int rateLimitPerMinute;

    @Value("${stockbuddy.kafka.job-dispatch-topic:stockbuddy.ai.job.dispatch}")
    private String jobDispatchTopic;

    @Value("${stockbuddy.internal.deadline-ms:60000}")
    private long deadlineMs;

    public JobOrchestrationService(AiJobMapper jobMapper, AiJobStepMapper stepMapper,
                                   AiOutboxEventMapper outboxMapper, PointLedgerService pointLedgerService,
                                   RedisLuaRateLimiter rateLimiter, ConcurrencySlotManager slotManager,
                                   JobFinalizeService finalizeService,
                                   StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.jobMapper = jobMapper;
        this.stepMapper = stepMapper;
        this.outboxMapper = outboxMapper;
        this.pointLedgerService = pointLedgerService;
        this.rateLimiter = rateLimiter;
        this.slotManager = slotManager;
        this.finalizeService = finalizeService;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public JobView createJob(Long userId, String jobType, Map<String, Object> input,
                             String aiSource, String idempotencyKey, int points, int progressTotal) {
        String type = normalizeJobType(jobType);
        String key = normalizeIdempotencyKey(userId, idempotencyKey);
        AiJob existing = jobMapper.selectByIdempotencyKey(key);
        if (existing != null) {
            if (!userId.equals(existing.getUserId())) {
                throw new BusinessException(ErrorCode.CONFLICT, "幂等键已被占用");
            }
            return toView(existing, stepsOf(existing.getJobId()));
        }

        if (!rateLimiter.tryAcquire("sb2:rate:job:" + userId, rateLimitPerMinute, Duration.ofMinutes(1))) {
            throw new BusinessException(ErrorCode.RATE_LIMITED);
        }
        if (!slotManager.tryAcquire(userId, maxConcurrentJobs, Duration.ofMinutes(30))) {
            throw new BusinessException(ErrorCode.CONCURRENCY_EXCEEDED);
        }
        registerRollbackRelease(userId);

        String jobId = "job-" + UUID.randomUUID().toString().replace("-", "");
        String traceId = currentTraceId();
        boolean byok = "BYOK".equalsIgnoreCase(aiSource);
        String source = byok ? "BYOK" : "SITE";

        String feature = PointLedgerService.jobFeatureLabel(type);
        PointLedgerService.LedgerContext chargeContext = new PointLedgerService.LedgerContext(
                feature, null, null, null, null, jobId, feature);
        int charged = pointLedgerService.chargeJob(userId, points, jobId, byok, chargeContext);

        AiJob job = new AiJob();
        job.setJobId(jobId);
        job.setUserId(userId);
        job.setJobType(type);
        job.setStatus("QUEUED");
        job.setAiSource(source);
        job.setPointsCharged(charged);
        job.setProgressCurrent(0);
        job.setProgressTotal(Math.max(0, progressTotal));
        job.setInputJson(toJson(input == null ? Map.of() : input));
        job.setIdempotencyKey(key);
        job.setTraceId(traceId);
        jobMapper.insert(job);

        insertOutbox(job, input == null ? Map.of() : input, deadlineMs);
        publishAfterCommit(jobId, "QUEUED");
        return toView(job, List.of());
    }

    public List<JobView> listJobs(Long userId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        return jobMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AiJob>()
                        .eq(AiJob::getUserId, userId)
                        .orderByDesc(AiJob::getCreatedAt)
                        .last("LIMIT " + safeLimit))
                .stream().map(job -> toView(job, stepsOf(job.getJobId()))).toList();
    }

    public JobView getJob(Long userId, String jobId) {
        AiJob job = loadOwned(userId, jobId);
        return toView(job, stepsOf(jobId));
    }

    @Transactional
    public void cancel(Long userId, String jobId) {
        AiJob job = loadOwned(userId, jobId);
        if (TERMINAL.contains(job.getStatus())) {
            throw new BusinessException(ErrorCode.CONFLICT, "任务已结束，无法取消");
        }
        if ("QUEUED".equals(job.getStatus())) {
            boolean cancelled = finalizeService.cancelQueued(jobId);
            if (!cancelled) {
                throw new BusinessException(ErrorCode.CONFLICT, "任务已开始，请稍后重试");
            }
            return;
        }
        if (jobMapper.markCancelling(jobId) == 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "任务状态已变化，请刷新后重试");
        }
        redisTemplate.opsForValue().set("sb2:job:cancel:" + jobId, "1", Duration.ofHours(24));
        finalizeService.publishStatus(jobId, "CANCELLING", null);
    }

    public void assertOwned(Long userId, String jobId) {
        loadOwned(userId, jobId);
    }

    public AiJob loadOwned(Long userId, String jobId) {
        AiJob job = jobMapper.selectById(jobId);
        if (job == null || !userId.equals(job.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "任务不存在");
        }
        return job;
    }

    public JobView toView(AiJob job, List<AiJobStep> steps) {
        List<JobStepView> stepViews = steps == null ? List.of() : steps.stream()
                .map(step -> new JobStepView(
                        step.getStepNo() == null ? 0 : step.getStepNo(),
                        step.getStepKey(), step.getStatus(), step.getOutputJson(),
                        step.getStartedAt(), step.getFinishedAt()))
                .toList();
        return new JobView(job.getJobId(), job.getJobType(), job.getStatus(), job.getAiSource(),
                job.getTraceId(),
                job.getPointsCharged() == null ? 0 : job.getPointsCharged(),
                job.getProgressCurrent() == null ? 0 : job.getProgressCurrent(),
                job.getProgressTotal() == null ? 0 : job.getProgressTotal(),
                job.getProgressText(), job.getResultType(), job.getResultId(),
                job.getErrorCode(), job.getErrorMessage(), job.getCreatedAt(),
                job.getStartedAt(), job.getFinishedAt(),
                pointLedgerService.isJobRefunded(job.getUserId(), job.getJobId()), stepViews);
    }

    // ------------------------------------------------------------------ internals

    private List<AiJobStep> stepsOf(String jobId) {
        return stepMapper.selectByJob(jobId);
    }

    private String normalizeJobType(String jobType) {
        String type = jobType == null ? "" : jobType.trim().toUpperCase(Locale.ROOT);
        if (!JOB_TYPES.contains(type)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "不支持的 jobType: " + jobType);
        }
        return type;
    }

    private String normalizeIdempotencyKey(Long userId, String raw) {
        String key = raw == null || raw.isBlank()
                ? "auto:" + userId + ":" + UUID.randomUUID().toString().replace("-", "")
                : raw.trim();
        if (key.length() > 96) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "幂等键不能超过 96 个字符");
        }
        return key;
    }

    private void insertOutbox(AiJob job, Map<String, Object> input, long deadline) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("schemaVersion", 1);
        payload.put("jobId", job.getJobId());
        payload.put("jobType", job.getJobType());
        payload.put("userId", job.getUserId());
        payload.put("aiSource", job.getAiSource());
        payload.put("input", input);
        payload.put("traceId", job.getTraceId());
        payload.put("deadlineEpochMs", System.currentTimeMillis() + deadline);
        try {
            AiOutboxEvent event = new AiOutboxEvent();
            event.setEventId(UUID.randomUUID().toString());
            event.setAggregateId(job.getJobId());
            event.setTopic(jobDispatchTopic);
            event.setMessageKey(job.getJobId());
            event.setTraceId(job.getTraceId());
            event.setPayloadJson(objectMapper.writeValueAsString(payload));
            event.setStatus("NEW");
            event.setRetryCount(0);
            event.setNextRetryAt(LocalDateTime.now());
            outboxMapper.insert(event);
        } catch (JsonProcessingException ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "任务派发消息序列化失败");
        }
    }

    private void registerRollbackRelease(Long userId) {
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

    private void publishAfterCommit(String jobId, String status) {
        Runnable action = () -> finalizeService.publishStatus(jobId, status, null);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private String toJson(Map<String, Object> input) {
        try {
            return objectMapper.writeValueAsString(input);
        } catch (JsonProcessingException ex) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "任务输入无法序列化");
        }
    }

    private String currentTraceId() {
        String traceId = MDC.get(TraceMdcFilter.TRACE_ID);
        return traceId == null ? UUID.randomUUID().toString().replace("-", "") : traceId;
    }
}
