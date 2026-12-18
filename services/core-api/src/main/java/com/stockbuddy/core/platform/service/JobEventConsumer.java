package com.stockbuddy.core.platform.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.TraceIds;
import com.stockbuddy.core.domain.entity.AiJob;
import com.stockbuddy.core.domain.entity.AiJobStep;
import com.stockbuddy.core.domain.mapper.AiJobMapper;
import com.stockbuddy.core.domain.mapper.AiJobStepMapper;
import com.stockbuddy.core.service.SseProgressBroker;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Kafka consumer of {@code stockbuddy.ai.job.event} (H-05). Manual ack: progress/step rows
 * are persisted (or recognised as idempotent duplicates) before the offset is committed.
 *
 * <p>A terminal event also persists the sanitised holding-health report, refunds failed or
 * cancelled jobs and releases the concurrency slot.
 */
@Component
public class JobEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(JobEventConsumer.class);
    private static final Set<String> TERMINAL =
            Set.of("CANCELLED", "DONE", "PARTIAL", "ERROR");
    private static final Set<String> TERMINAL_STEP = Set.of("DONE", "FAILED", "SKIPPED");

    private final JobFinalizeService finalizeService;
    private final AiJobMapper jobMapper;
    private final AiJobStepMapper stepMapper;
    private final SseProgressBroker sseProgressBroker;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public JobEventConsumer(JobFinalizeService finalizeService,
                            AiJobMapper jobMapper, AiJobStepMapper stepMapper,
                            SseProgressBroker sseProgressBroker, StringRedisTemplate redisTemplate,
                            ObjectMapper objectMapper) {
        this.finalizeService = finalizeService;
        this.jobMapper = jobMapper;
        this.stepMapper = stepMapper;
        this.sseProgressBroker = sseProgressBroker;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(
            topics = "${stockbuddy.kafka.job-event-topic:stockbuddy.ai.job.event}",
            groupId = "${stockbuddy.kafka.job-event-group:stockbuddy-core-job-event}")
    public void onEvent(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        String traceId = TraceIds.ofPayload(record.value(), objectMapper);
        TraceIds.bind(traceId);
        try {
            process(record.value());
            acknowledgment.acknowledge();
            log.info("job event processed key={}", record.key());
        } catch (Exception ex) {
            // Rethrow without ack so Spring Kafka DefaultErrorHandler retries and routes to DLQ.
            log.error("job event processing failed key={} trace={} err={}",
                    record.key(), traceId, ex.getMessage());
            throw ex instanceof RuntimeException runtime ? runtime : new IllegalStateException(ex);
        } finally {
            TraceIds.clear();
        }
    }

    public void process(String payloadJson) {
        JsonNode root = parse(payloadJson);
        String jobId = root.path("jobId").asText("");
        if (jobId.isBlank()) {
            return;
        }
        AiJob job = jobMapper.selectById(jobId);
        if (job == null || TERMINAL.contains(job.getStatus())) {
            return; // idempotent duplicate
        }

        int current = root.path("progress").path("current").asInt(
                job.getProgressCurrent() == null ? 0 : job.getProgressCurrent());
        int total = root.path("progress").path("total").asInt(
                job.getProgressTotal() == null ? 0 : job.getProgressTotal());
        String text = root.path("progress").path("text").asText(null);
        String status = root.path("status").asText("RUNNING").toUpperCase();

        boolean cancelRequested = Boolean.TRUE.equals(redisTemplate.hasKey("sb2:job:cancel:" + jobId));
        if (cancelRequested) {
            finalizeService.finalizeJob(jobId, "CANCELLED", current, total,
                    "用户取消任务", "JOB_CANCELLED", "用户取消任务", null, null, null, null);
            return;
        }

        if (TERMINAL.contains(status)) {
            JsonNode result = root.path("result");
            String report = result.path("reportMarkdown").asText(null);
            String snapshot = result.path("snapshot").isMissingNode()
                    ? null : result.path("snapshot").toString();
            String modelName = result.path("modelName").asText(
                    root.path("modelName").asText(null));
            String promptVersion = result.path("promptVersion").asText(null);
            String errorCode = root.path("error").path("code").asText(
                    root.path("errorCode").asText(null));
            String errorMessage = root.path("error").path("message").asText(
                    root.path("errorMessage").asText(null));
            finalizeService.finalizeJob(jobId, status, current, total, text,
                    errorCode, errorMessage, report, snapshot, modelName, promptVersion);
            return;
        }

        if ("RUNNING".equals(status)) {
            jobMapper.markRunning(jobId);
        }
        jobMapper.touchProgress(jobId, current, total, text);
        JsonNode step = root.path("step");
        if (step.isObject()) {
            upsertStep(jobId, step);
        }
        publishProgress(jobId, status, current, total, text, step);
    }

    private void upsertStep(String jobId, JsonNode step) {
        int stepNo = step.path("stepNo").asInt(0);
        String stepKey = step.path("stepKey").asText("step-" + stepNo);
        String status = step.path("status").asText("RUNNING").toUpperCase();
        String output = step.path("output").isMissingNode() ? null : step.path("output").toString();
        AiJobStep existing = stepMapper.selectOne(jobId, stepNo);
        if (existing == null) {
            AiJobStep row = new AiJobStep();
            row.setJobId(jobId);
            row.setStepNo(stepNo);
            row.setStepKey(stepKey);
            row.setStatus(status);
            row.setOutputJson(output);
            row.setStartedAt(LocalDateTime.now());
            if (TERMINAL_STEP.contains(status)) {
                row.setFinishedAt(LocalDateTime.now());
            }
            stepMapper.insert(row);
            return;
        }
        LocalDateTime finishedAt = TERMINAL_STEP.contains(status) ? LocalDateTime.now() : null;
        stepMapper.updateStep(jobId, stepNo, status, output, finishedAt);
    }

    private void publishProgress(String jobId, String status, int current, int total, String text,
                                 JsonNode step) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jobId", jobId);
        payload.put("status", status);
        payload.put("progressCurrent", current);
        payload.put("progressTotal", total);
        if (text != null) {
            payload.put("progressText", text);
        }
        if (step != null && step.isObject()) {
            payload.put("stepNo", step.path("stepNo").asInt(0));
            payload.put("stepKey", step.path("stepKey").asText(null));
            payload.put("stepStatus", step.path("status").asText(null));
        }
        sseProgressBroker.publish(jobId, "job-progress", payload);
    }

    private JsonNode parse(String json) {
        try {
            JsonNode root = objectMapper.readTree(json == null ? "{}" : json);
            return root == null ? objectMapper.createObjectNode() : root;
        } catch (JsonProcessingException ex) {
            throw new BusinessException(com.stockbuddy.core.common.ErrorCode.VALIDATION_ERROR,
                    "非法任务事件 JSON");
        }
    }
}
