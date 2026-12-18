package com.stockbuddy.core.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.TraceIds;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Manual-immediate Kafka consumer. The offset is acknowledged only after the event has
 * been fully persisted (or determined to be an idempotent duplicate).
 */
@Component
public class ValuationEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(ValuationEventConsumer.class);

    private final TaskEventRouter eventRouter;
    private final ObjectMapper objectMapper;

    public ValuationEventConsumer(TaskEventRouter eventRouter, ObjectMapper objectMapper) {
        this.eventRouter = eventRouter;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(
            topics = "${stockbuddy.kafka.event-topic:stockbuddy.ai.task.event}",
            groupId = "${stockbuddy.kafka.event-group:stockbuddy-core-event}")
    public void onEvent(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        // O-04: the Python event echoes the dispatch traceId; bind it so every log line
        // of this consumer (and any HMAC call made while processing) shares the trace.
        String traceId = TraceIds.ofPayload(record.value(), objectMapper);
        TraceIds.bind(traceId);
        try {
            eventRouter.route(record.value());
            acknowledgment.acknowledge();
            log.info("task event processed key={}", record.key());
        } catch (Exception ex) {
            // Rethrow without ack so Spring Kafka DefaultErrorHandler retries transient errors
            // and routes unrecoverable / poison-pill records to stockbuddy.ai.task.dlq.
            log.error("task event processing failed key={} trace={} err={}",
                    record.key(), traceId, ex.getMessage());
            throw ex instanceof RuntimeException runtime ? runtime : new IllegalStateException(ex);
        } finally {
            TraceIds.clear();
        }
    }
}
