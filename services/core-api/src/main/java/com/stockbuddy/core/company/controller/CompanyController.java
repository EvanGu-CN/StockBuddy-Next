package com.stockbuddy.core.company.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.company.domain.FundamentalsView;
import com.stockbuddy.core.company.domain.PriceReferencesView;
import com.stockbuddy.core.company.service.FundamentalService;
import com.stockbuddy.core.company.service.PriceReferenceService;
import com.stockbuddy.core.security.UserContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Company fundamentals and read-only price references for one watchlist row.
 *
 * <p>Both routes sit next to the frozen {@code /{id}/history} route and keep the watchlist
 * {@code user_id} isolation: another user's id answers {@code 404}.
 */
@RestController
@RequestMapping("/api/v2/stocks")
public class CompanyController {

    private final FundamentalService fundamentalService;
    private final PriceReferenceService priceReferenceService;

    public CompanyController(FundamentalService fundamentalService,
                             PriceReferenceService priceReferenceService) {
        this.fundamentalService = fundamentalService;
        this.priceReferenceService = priceReferenceService;
    }

    @GetMapping("/{id}/fundamentals")
    public ApiResponse<FundamentalsView> fundamentals(@PathVariable Long id,
                                                      @RequestParam(name = "refresh", defaultValue = "false")
                                                      boolean refresh) {
        Long userId = UserContext.requireUserId();
        return ApiResponse.ok(fundamentalService.fundamentals(userId, id, refresh));
    }

    @GetMapping("/{id}/price-references")
    public ApiResponse<PriceReferencesView> priceReferences(@PathVariable Long id) {
        Long userId = UserContext.requireUserId();
        return ApiResponse.ok(priceReferenceService.references(userId, id));
    }
}
