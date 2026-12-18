package com.stockbuddy.core.platform.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.stockbuddy.core.controller.dto.BatchView;

/**
 * Detail of either task kind. Exactly one of {@code job} / {@code batch} is non-null.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record TaskDetailView(TaskCenterView task, JobView job, BatchView batch) {
}
