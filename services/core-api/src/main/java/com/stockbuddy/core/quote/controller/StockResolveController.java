package com.stockbuddy.core.quote.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.quote.domain.ResolveResult;
import com.stockbuddy.core.quote.service.StockResolveService;
import com.stockbuddy.core.security.UserContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Symbol lookup for the add-to-watchlist flow. A literal {@code /resolve} segment never
 * collides with the frozen {@code /api/v2/stocks/{id}} routes.
 */
@RestController
@RequestMapping("/api/v2/stocks")
public class StockResolveController {

    private final StockResolveService resolveService;

    public StockResolveController(StockResolveService resolveService) {
        this.resolveService = resolveService;
    }

    @GetMapping("/resolve")
    public ApiResponse<ResolveResult> resolve(@RequestParam("q") String q,
                                              @RequestParam(name = "limit", defaultValue = "10") int limit) {
        Long userId = UserContext.requireUserId();
        return ApiResponse.ok(resolveService.resolve(userId, q, limit));
    }
}
