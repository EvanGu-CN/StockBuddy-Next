package com.stockbuddy.core.company.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.company.domain.AhPremiumView;
import com.stockbuddy.core.company.service.AhPremiumService;
import com.stockbuddy.core.security.UserContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A/H premium for one dual-listed entity. A literal {@code /ah-premium} segment never
 * collides with the frozen {@code /quotes/{market}/{secid}/kline} route.
 *
 * <p>Either side of the pair works as the path entity, and nothing is merged: the response
 * names both listings explicitly.
 */
@RestController
@RequestMapping("/api/v2/quotes")
public class AhPremiumController {

    private final AhPremiumService premiumService;

    public AhPremiumController(AhPremiumService premiumService) {
        this.premiumService = premiumService;
    }

    @GetMapping("/{market}/{secid}/ah-premium")
    public ApiResponse<AhPremiumView> premium(@PathVariable String market, @PathVariable String secid) {
        UserContext.requireUserId();
        return ApiResponse.ok(premiumService.premium(market, secid));
    }
}
