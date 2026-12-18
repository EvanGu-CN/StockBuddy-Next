package com.stockbuddy.core.company.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Company-domain tunables.
 */
@Component
@ConfigurationProperties(prefix = "stockbuddy.company")
public class CompanyProperties {

    /** How long a persisted snapshot is trusted before a refresh is attempted. */
    private int fundamentalsTtlHours = 24;
    /** Maximum report periods requested from upstream (and returned). */
    private int maxPeriods = 8;
    /** Hard wall-clock budget for one upstream call. */
    private int upstreamTimeoutMs = 3000;
    /** How long a persisted PE/PB series is trusted before a refresh is attempted. */
    private int valuationHistoryTtlHours = 24;
    /** HKD/CNY cache TTL (design doc §7.9: 1 hour). */
    private int fxCacheSeconds = 3600;
    /** Last known good FX rate kept for degradation when the feed is down. */
    private int fxLastGoodTtlSeconds = 604800;
    /** Price-reference window and gate thresholds (design doc §7.4). */
    private final PriceReference priceReference = new PriceReference();

    public static class PriceReference {

        /** Quote date vs newest report date: beyond this gap no implied price is emitted. */
        private int maxGapDays = 3;
        /** Percentile window in years. */
        private int windowYears = 5;
        /** Minimum history points before a percentile is considered meaningful. */
        private int minSamples = 60;

        public int getMaxGapDays() {
            return maxGapDays;
        }

        public void setMaxGapDays(int maxGapDays) {
            this.maxGapDays = maxGapDays;
        }

        public int getWindowYears() {
            return windowYears;
        }

        public void setWindowYears(int windowYears) {
            this.windowYears = windowYears;
        }

        public int getMinSamples() {
            return minSamples;
        }

        public void setMinSamples(int minSamples) {
            this.minSamples = minSamples;
        }
    }

    public int getFundamentalsTtlHours() {
        return fundamentalsTtlHours;
    }

    public void setFundamentalsTtlHours(int fundamentalsTtlHours) {
        this.fundamentalsTtlHours = fundamentalsTtlHours;
    }

    public int getMaxPeriods() {
        return maxPeriods;
    }

    public void setMaxPeriods(int maxPeriods) {
        this.maxPeriods = maxPeriods;
    }

    public int getUpstreamTimeoutMs() {
        return upstreamTimeoutMs;
    }

    public void setUpstreamTimeoutMs(int upstreamTimeoutMs) {
        this.upstreamTimeoutMs = upstreamTimeoutMs;
    }

    public int getValuationHistoryTtlHours() {
        return valuationHistoryTtlHours;
    }

    public void setValuationHistoryTtlHours(int valuationHistoryTtlHours) {
        this.valuationHistoryTtlHours = valuationHistoryTtlHours;
    }

    public int getFxCacheSeconds() {
        return fxCacheSeconds;
    }

    public void setFxCacheSeconds(int fxCacheSeconds) {
        this.fxCacheSeconds = fxCacheSeconds;
    }

    public int getFxLastGoodTtlSeconds() {
        return fxLastGoodTtlSeconds;
    }

    public void setFxLastGoodTtlSeconds(int fxLastGoodTtlSeconds) {
        this.fxLastGoodTtlSeconds = fxLastGoodTtlSeconds;
    }

    public PriceReference getPriceReference() {
        return priceReference;
    }
}
