package com.stockbuddy.core.platform.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDateTime;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record JobStepView(
        int stepNo,
        String stepKey,
        String status,
        String outputJson,
        LocalDateTime startedAt,
        LocalDateTime finishedAt) {
}
