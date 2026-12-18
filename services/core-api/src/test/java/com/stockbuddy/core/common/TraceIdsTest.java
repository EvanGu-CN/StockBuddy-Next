package com.stockbuddy.core.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static org.assertj.core.api.Assertions.assertThat;

/** O-04: the Kafka consumers must be able to join the batch trace from the event payload. */
class TraceIdsTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void extractsTraceIdAndBindsItIntoMdc() {
        assertThat(TraceIds.ofPayload("{\"traceId\":\"trace-o04\"}", objectMapper))
                .isEqualTo("trace-o04");
        assertThat(TraceIds.ofPayload("{}", objectMapper)).isNull();
        assertThat(TraceIds.ofPayload("not-json", objectMapper)).isNull();
        assertThat(TraceIds.ofPayload(null, objectMapper)).isNull();

        TraceIds.bind("trace-o04");
        assertThat(MDC.get(TraceMdcFilter.TRACE_ID)).isEqualTo("trace-o04");
        TraceIds.clear();
        assertThat(MDC.get(TraceMdcFilter.TRACE_ID)).isNull();
    }
}
