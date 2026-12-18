package com.stockbuddy.core.market.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.market.domain.IndexValuationView;
import com.stockbuddy.core.market.domain.MarketOverviewView;
import com.stockbuddy.core.market.service.MarketService;
import com.stockbuddy.core.security.UserContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Market observation endpoints (N-02). Login is required for every route; the data itself is
 * public and identical for all users, so no route accepts a user dimension.
 */
@RestController
@RequestMapping("/api/v2/market")
public class MarketController {

    private final MarketService marketService;

    public MarketController(MarketService marketService) {
        this.marketService = marketService;
    }

    @GetMapping("/overview")
    public ApiResponse<MarketOverviewView> overview() {
        UserContext.requireUserId();
        return ApiResponse.ok(marketService.overview());
    }

    @GetMapping("/indices/{code}/valuation-percentile")
    public ApiResponse<IndexValuationView> valuationPercentile(
            @PathVariable String code,
            @RequestParam(defaultValue = "5y") String window,
            @RequestParam(defaultValue = "false") boolean refresh) {
        UserContext.requireUserId();
        return ApiResponse.ok(marketService.valuationPercentile(code, window, refresh));
    }

    @PostMapping("/refresh")
    public ApiResponse<MarketOverviewView> refresh() {
        Long userId = UserContext.requireUserId();
        return ApiResponse.ok(marketService.refresh(userId));
    }
}
