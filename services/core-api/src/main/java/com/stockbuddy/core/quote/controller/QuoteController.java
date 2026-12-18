package com.stockbuddy.core.quote.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.quote.domain.KlineView;
import com.stockbuddy.core.quote.domain.QuoteBatch;
import com.stockbuddy.core.quote.domain.QuoteTarget;
import com.stockbuddy.core.quote.dto.QuoteRefreshRequest;
import com.stockbuddy.core.quote.service.KlineService;
import com.stockbuddy.core.quote.service.QuoteService;
import com.stockbuddy.core.security.UserContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Public quote endpoints (Phase A–D routes stay untouched; this is a new domain).
 *
 * <p>Both endpoints always answer {@code 200} when the caller is authenticated: an upstream
 * outage is expressed through {@code sourceHealth} and {@code null} prices, never a 5xx.
 */
@RestController
@RequestMapping("/api/v2/quotes")
public class QuoteController {

    private final QuoteService quoteService;
    private final KlineService klineService;

    public QuoteController(QuoteService quoteService, KlineService klineService) {
        this.quoteService = quoteService;
        this.klineService = klineService;
    }

    @GetMapping
    public ApiResponse<QuoteBatch> quotes(@RequestParam("targets") String targets) {
        UserContext.requireUserId();
        return ApiResponse.ok(quoteService.quotes(QuoteTarget.parse(targets)));
    }

    @PostMapping("/refresh")
    public ApiResponse<QuoteBatch> refresh(@RequestBody(required = false) QuoteRefreshRequest request) {
        Long userId = UserContext.requireUserId();
        List<QuoteTarget> targets = request == null || request.targets() == null || request.targets().isBlank()
                ? List.of()
                : QuoteTarget.parse(request.targets());
        return ApiResponse.ok(quoteService.refresh(userId, targets));
    }

    /**
     * Daily bars for one entity plus the caller's own ladder / AI band overlay.
     * An upstream outage answers {@code status=DOWN} with no bars rather than an error.
     */
    @GetMapping("/{market}/{secid}/kline")
    public ApiResponse<KlineView> kline(@PathVariable String market,
                                        @PathVariable String secid,
                                        @RequestParam(name = "range", defaultValue = "1y") String range) {
        Long userId = UserContext.requireUserId();
        return ApiResponse.ok(klineService.kline(userId, market, secid, range));
    }
}
