package com.stockbuddy.core.platform.domain;

import java.util.List;

/**
 * M-06 paged unified task list. {@code total} counts both sources with the same filters;
 * {@code offset} is the clamped offset actually served.
 */
public record TaskPageView(List<TaskCenterView> items, long total, int offset, int limit) {

    public TaskPageView {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
