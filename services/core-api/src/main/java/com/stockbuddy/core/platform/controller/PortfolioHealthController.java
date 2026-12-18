package com.stockbuddy.core.platform.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.platform.domain.HealthRunRequest;
import com.stockbuddy.core.platform.domain.HoldingHealthReportView;
import com.stockbuddy.core.platform.domain.JobView;
import com.stockbuddy.core.platform.service.PortfolioHealthService;
import com.stockbuddy.core.security.UserContext;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Holding-health endpoints (H-05). Submission creates an {@code ai_jobs(HOLDING_HEALTH)};
 * the report is written to {@code holding_health_reports} when the job finishes.
 */
@RestController
@RequestMapping("/api/v2/portfolio")
public class PortfolioHealthController {

    private final PortfolioHealthService healthService;

    public PortfolioHealthController(PortfolioHealthService healthService) {
        this.healthService = healthService;
    }

    @PostMapping("/health/runs")
    public ApiResponse<JobView> submit(@Valid @RequestBody(required = false) HealthRunRequest request,
                                       @RequestHeader(name = "Idempotency-Key", required = false)
                                       String idempotencyKey) {
        return ApiResponse.ok(healthService.submit(UserContext.requireUserId(), request, idempotencyKey));
    }

    @GetMapping("/health/reports")
    public ApiResponse<List<HoldingHealthReportView>> reports(
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ApiResponse.ok(healthService.reports(UserContext.requireUserId(), limit));
    }
}
