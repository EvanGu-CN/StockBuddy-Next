package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.domain.entity.AiOutboxEvent;
import com.stockbuddy.core.domain.mapper.AiOutboxEventMapper;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Transactional Outbox relay: atomically claims a short lease per event (preventing
 * multi-instance duplicate dispatch), publishes to Kafka with acks=all outside any
 * DB transaction, then commits PENDING -> DISPATCHED and SENT together.
 */
@Component
public class OutboxRelayScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayScheduler.class);

    private final AiOutboxEventMapper outboxMapper;
    private final AiTaskItemMapper taskItemMapper;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    @Value("${stockbuddy.outbox.batch-size:20}")
    private int batchSize;

    @Value("${stockbuddy.outbox.send-timeout-ms:5000}")
    private long sendTimeoutMs;

    @Value("${stockbuddy.outbox.max-retry:5}")
    private int maxRetry;

    @Value("${stockbuddy.outbox.lease-seconds:30}")
    private long leaseSeconds;

    public OutboxRelayScheduler(AiOutboxEventMapper outboxMapper, AiTaskItemMapper taskItemMapper,
                                KafkaTemplate<String, String> kafkaTemplate, ObjectMapper objectMapper,
                                TransactionTemplate transactionTemplate) {
        this.outboxMapper = outboxMapper;
        this.taskItemMapper = taskItemMapper;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
    }

    @Scheduled(initialDelayString = "${stockbuddy.outbox.initial-delay-ms:5000}",
            fixedDelayString = "${stockbuddy.outbox.poll-interval-ms:2000}")
    public void scheduledRelay() {
        try {
            relayOnce();
        } catch (Exception ex) {
            log.warn("outbox relay cycle failed: {}", ex.getMessage());
        }
    }

    public int relayOnce() {
        LocalDateTime now = LocalDateTime.now();
        List<AiOutboxEvent> events = outboxMapper.selectList(new LambdaQueryWrapper<AiOutboxEvent>()
                .eq(AiOutboxEvent::getStatus, "NEW")
                .le(AiOutboxEvent::getNextRetryAt, now)
                .orderByAsc(AiOutboxEvent::getId)
                .last("LIMIT " + Math.max(1, batchSize)));

        int sent = 0;
        long effectiveLeaseSeconds = Math.max(leaseSeconds, (sendTimeoutMs / 1000L) * 2 + 5);
        for (AiOutboxEvent event : events) {
            LocalDateTime claimTime = LocalDateTime.now();
            LocalDateTime leaseUntil = claimTime.plusSeconds(effectiveLeaseSeconds);
            if (outboxMapper.claimLease(event.getEventId(), claimTime, leaseUntil) == 0) {
                continue;
            }
            try {
                kafkaTemplate.send(event.getTopic(), event.getMessageKey(), event.getPayloadJson())
                        .get(sendTimeoutMs, TimeUnit.MILLISECONDS);
                JsonNode payload = objectMapper.readTree(event.getPayloadJson());
                String subTaskId = payload.path("subTaskId").asText("");
                transactionTemplate.executeWithoutResult(status -> {
                    if (!subTaskId.isBlank()) {
                        taskItemMapper.markDispatched(subTaskId);
                    }
                    outboxMapper.markSent(event.getEventId());
                });
                sent++;
            } catch (Exception ex) {
                int retries = event.getRetryCount() == null ? 0 : event.getRetryCount();
                String status = retries + 1 >= maxRetry ? "FAILED" : "NEW";
                LocalDateTime nextRetry = LocalDateTime.now()
                        .plusSeconds(Math.min(60, (long) Math.pow(2, retries + 1)));
                outboxMapper.markFailed(event.getEventId(), status, nextRetry, truncate(ex.getMessage()));
                log.warn("outbox event {} failed (retry {}): {}", event.getEventId(), retries + 1, ex.getMessage());
            }
        }
        return sent;
    }

    private String truncate(String message) {
        if (message == null) {
            return null;
        }
        return message.length() > 480 ? message.substring(0, 480) : message;
    }
}
