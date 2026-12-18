package com.stockbuddy.core.controller.dto;

import java.time.LocalDate;

public record PointSummary(int balance, LocalDate periodStart, LocalDate periodEnd, int weeklyLimit) {
}
