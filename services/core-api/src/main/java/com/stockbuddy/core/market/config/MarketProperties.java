package com.stockbuddy.core.market.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Market-observation tunables (N-02). Everything lives in {@code application.yml} so
 * operations can retune cache TTLs, throttling and sync cadence without a code change.
 */
@Component
@ConfigurationProperties(prefix = "stockbuddy.market")
public class MarketProperties {

    /** Section cache TTL while the A-share session is open. */
    private int cacheOpenSeconds = 60;
    /** Section cache TTL outside trading hours. */
    private int cacheClosedSeconds = 600;
    /** How long a last known good section payload is kept for degradation. */
    private int lastGoodTtlSeconds = 604800;
    /** Hard wall-clock budget for one upstream market call. */
    private int upstreamTimeoutMs = 8000;
    /**
     * 上游失败后短时间内直接复用降级结果，避免同一故障被每个请求重复等待超时。
     * 只影响段级降级结果的复用，不影响状态、错误原因与 last-good 数据的如实展示。
     */
    private int failureCacheSeconds = 30;
    /** Refresh endpoint throttle: allowed calls per window, per user. */
    private int refreshLimit = 3;
    private int refreshWindowSeconds = 10;
    /** Minimum valuation samples before a percentile is published. */
    private int minSamples = 250;
    /** Valuation series window in years. */
    private int valuationYears = 5;
    /** How many boards are kept per kind (gainers / losers / inflow). */
    private int sectorTop = 10;
    /** Scheduler cadence for index / breadth / sector snapshots. */
    private int syncIntervalMs = 300000;
    private int syncInitialDelayMs = 30000;
    /** Valuation series refresh cadence (daily). */
    private int valuationSyncIntervalMs = 3600000;
    private String timezone = "Asia/Shanghai";

    public Duration cacheTtl(boolean sessionOpen) {
        return Duration.ofSeconds(sessionOpen ? cacheOpenSeconds : cacheClosedSeconds);
    }

    public Duration lastGoodTtl() {
        return Duration.ofSeconds(lastGoodTtlSeconds);
    }

    public Duration refreshWindow() {
        return Duration.ofSeconds(refreshWindowSeconds);
    }

    public Duration failureTtl() {
        return Duration.ofSeconds(failureCacheSeconds);
    }

    public int getFailureCacheSeconds() {
        return failureCacheSeconds;
    }

    public void setFailureCacheSeconds(int failureCacheSeconds) {
        this.failureCacheSeconds = failureCacheSeconds;
    }

    public int getCacheOpenSeconds() {
        return cacheOpenSeconds;
    }

    public void setCacheOpenSeconds(int cacheOpenSeconds) {
        this.cacheOpenSeconds = cacheOpenSeconds;
    }

    public int getCacheClosedSeconds() {
        return cacheClosedSeconds;
    }

    public void setCacheClosedSeconds(int cacheClosedSeconds) {
        this.cacheClosedSeconds = cacheClosedSeconds;
    }

    public int getLastGoodTtlSeconds() {
        return lastGoodTtlSeconds;
    }

    public void setLastGoodTtlSeconds(int lastGoodTtlSeconds) {
        this.lastGoodTtlSeconds = lastGoodTtlSeconds;
    }

    public int getUpstreamTimeoutMs() {
        return upstreamTimeoutMs;
    }

    public void setUpstreamTimeoutMs(int upstreamTimeoutMs) {
        this.upstreamTimeoutMs = upstreamTimeoutMs;
    }

    public int getRefreshLimit() {
        return refreshLimit;
    }

    public void setRefreshLimit(int refreshLimit) {
        this.refreshLimit = refreshLimit;
    }

    public int getRefreshWindowSeconds() {
        return refreshWindowSeconds;
    }

    public void setRefreshWindowSeconds(int refreshWindowSeconds) {
        this.refreshWindowSeconds = refreshWindowSeconds;
    }

    public int getMinSamples() {
        return minSamples;
    }

    public void setMinSamples(int minSamples) {
        this.minSamples = minSamples;
    }

    public int getValuationYears() {
        return valuationYears;
    }

    public void setValuationYears(int valuationYears) {
        this.valuationYears = valuationYears;
    }

    public int getSectorTop() {
        return sectorTop;
    }

    public void setSectorTop(int sectorTop) {
        this.sectorTop = sectorTop;
    }

    public int getSyncIntervalMs() {
        return syncIntervalMs;
    }

    public void setSyncIntervalMs(int syncIntervalMs) {
        this.syncIntervalMs = syncIntervalMs;
    }

    public int getSyncInitialDelayMs() {
        return syncInitialDelayMs;
    }

    public void setSyncInitialDelayMs(int syncInitialDelayMs) {
        this.syncInitialDelayMs = syncInitialDelayMs;
    }

    public int getValuationSyncIntervalMs() {
        return valuationSyncIntervalMs;
    }

    public void setValuationSyncIntervalMs(int valuationSyncIntervalMs) {
        this.valuationSyncIntervalMs = valuationSyncIntervalMs;
    }

    public String getTimezone() {
        return timezone;
    }

    public void setTimezone(String timezone) {
        this.timezone = timezone;
    }
}
