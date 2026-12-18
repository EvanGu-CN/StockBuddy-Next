package com.stockbuddy.core.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.controller.dto.PointLedgerView;
import com.stockbuddy.core.controller.dto.PointSummary;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.service.PointLedgerService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v2/points")
public class PointController {

    private final PointLedgerService pointLedgerService;

    public PointController(PointLedgerService pointLedgerService) {
        this.pointLedgerService = pointLedgerService;
    }

    @GetMapping
    public ApiResponse<PointSummary> summary() {
        return ApiResponse.ok(pointLedgerService.summary(UserContext.requireUserId()));
    }

    @GetMapping("/ledger")
    public ApiResponse<List<PointLedgerView>> ledger(@RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(pointLedgerService.recentLedger(UserContext.requireUserId(), limit));
    }
}
