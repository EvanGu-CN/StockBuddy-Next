package com.stockbuddy.core.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;

/**
 * O-04: trace-id propagation helpers shared by the Kafka consumers.
 *
 * <p>The dispatch payload carries the batch trace id created by the HTTP request; Python
 * echoes it on the result event. Binding it into MDC here makes every consumer log line
 * (and any downstream HMAC call) join the same trace.
 */
public final class TraceIds {

    private TraceIds() {
    }

    public static String ofPayload(String payloadJson, ObjectMapper objectMapper) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return null;
        }
        try {
            String traceId = objectMapper.readTree(payloadJson).path("traceId").asText(null);
            return traceId == null || traceId.isBlank() ? null : traceId;
        } catch (Exception ex) {
            return null;
        }
    }

    public static void bind(String traceId) {
        if (traceId != null && !traceId.isBlank()) {
            MDC.put(TraceMdcFilter.TRACE_ID, traceId);
        }
    }

    public static void clear() {
        MDC.remove(TraceMdcFilter.TRACE_ID);
    }
}
