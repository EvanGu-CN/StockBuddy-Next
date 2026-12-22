package com.stockbuddy.core.platform.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.market.config.MarketProperties;
import com.stockbuddy.core.quote.config.QuoteProperties;
import com.stockbuddy.core.security.UserContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 帮助中心用的实时参数（N-04）。
 *
 * <p>帮助页不硬编码积分、并发与限流数字，而是直接读同一份 `stockbuddy.*` 配置，
 * 这样「帮助内容与系统设置一致」是结构上保证的，而不是靠人工同步文案。
 */
@RestController
@RequestMapping("/api/v2/system")
public class SystemLimitsController {

    public record SystemLimitsView(int valuationUnitPoints,
                                   int researchUnitPoints,
                                   int askDypPoints,
                                   int holdingHealthPoints,
                                   int weeklyPointsLimit,
                                   int maxConcurrentBatches,
                                   int rateLimitPerMinute,
                                   int quoteRefreshLimit,
                                   int quoteRefreshWindowSeconds,
                                   int marketRefreshLimit,
                                   int marketRefreshWindowSeconds,
                                   int indexMinSamples,
                                   String engineVersion) {
    }

    @Value("${stockbuddy.governance.valuation-unit-points:1}")
    private int valuationUnitPoints;

    @Value("${stockbuddy.governance.research-unit-points:1}")
    private int researchUnitPoints;

    @Value("${stockbuddy.governance.ask-dyp-points:1}")
    private int askDypPoints;

    @Value("${stockbuddy.jobs.holding-health-points:2}")
    private int holdingHealthPoints;

    @Value("${stockbuddy.governance.weekly-points-limit:200}")
    private int weeklyPointsLimit;

    @Value("${stockbuddy.governance.max-concurrent-batches:3}")
    private int maxConcurrentBatches;

    @Value("${stockbuddy.governance.rate-limit-per-minute:30}")
    private int rateLimitPerMinute;

    @Value("${stockbuddy.valuation.engine-version:v2.0.0}")
    private String engineVersion;

    private final QuoteProperties quoteProperties;
    private final MarketProperties marketProperties;

    public SystemLimitsController(QuoteProperties quoteProperties, MarketProperties marketProperties) {
        this.quoteProperties = quoteProperties;
        this.marketProperties = marketProperties;
    }

    @GetMapping("/limits")
    public ApiResponse<SystemLimitsView> limits() {
        UserContext.requireUserId();
        return ApiResponse.ok(new SystemLimitsView(valuationUnitPoints, researchUnitPoints,
                askDypPoints, holdingHealthPoints, weeklyPointsLimit, maxConcurrentBatches, rateLimitPerMinute,
                quoteProperties.getRefreshLimit(), quoteProperties.getRefreshWindowSeconds(),
                marketProperties.getRefreshLimit(), marketProperties.getRefreshWindowSeconds(),
                marketProperties.getMinSamples(), engineVersion));
    }
}
