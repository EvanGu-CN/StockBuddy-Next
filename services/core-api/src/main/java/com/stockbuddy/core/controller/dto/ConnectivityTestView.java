package com.stockbuddy.core.controller.dto;

public record ConnectivityTestView(
        boolean ok,
        long latencyMs,
        String message,
        Integer hits,
        String model
) {
}
