package com.stockbuddy.core.quote.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Quote-domain tunables. All values live in {@code application.yml} so operations can
 * retune cache TTLs and throttling without a code change.
 */
@Component
@ConfigurationProperties(prefix = "stockbuddy.quote")
public class QuoteProperties {

    /** Hard cap per batch request (design doc target: 50 entities < 800ms). */
    private int maxTargets = 50;
    /** Cache TTL while the market of that entity is open. */
    private int cacheOpenSeconds = 10;
    /** Cache TTL outside trading hours. */
    private int cacheClosedSeconds = 600;
    /** How long the last known good snapshot is kept for degradation. */
    private int lastGoodTtlSeconds = 604800;
    /** Singleflight leader lease. */
    private int flightTtlSeconds = 5;
    /** How long a follower waits for the leader before degrading to last-known-good. */
    private int followerWaitMs = 1500;
    /** Hard wall-clock budget for one upstream batch call. */
    private int upstreamTimeoutMs = 3000;
    /** Dedicated upstream budget for daily K-line fetches (allows primary-to-backup failover). */
    private int klineUpstreamTimeoutMs = 5000;
    /** K-line Redis TTL (Appendix B: 300s). */
    private int klineCacheSeconds = 300;
    /** Refresh endpoint throttle: allowed calls per window, per user. */
    private int refreshLimit = 3;
    private int refreshWindowSeconds = 10;
    private String timezone = "Asia/Shanghai";

    public Duration cacheTtl(boolean marketOpen) {
        return Duration.ofSeconds(marketOpen ? cacheOpenSeconds : cacheClosedSeconds);
    }

    public Duration lastGoodTtl() {
        return Duration.ofSeconds(lastGoodTtlSeconds);
    }

    public Duration flightTtl() {
        return Duration.ofSeconds(flightTtlSeconds);
    }

    public Duration refreshWindow() {
        return Duration.ofSeconds(refreshWindowSeconds);
    }

    public int getMaxTargets() {
        return maxTargets;
    }

    public void setMaxTargets(int maxTargets) {
        this.maxTargets = maxTargets;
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

    public int getFlightTtlSeconds() {
        return flightTtlSeconds;
    }

    public void setFlightTtlSeconds(int flightTtlSeconds) {
        this.flightTtlSeconds = flightTtlSeconds;
    }

    public int getFollowerWaitMs() {
        return followerWaitMs;
    }

    public void setFollowerWaitMs(int followerWaitMs) {
        this.followerWaitMs = followerWaitMs;
    }

    public int getUpstreamTimeoutMs() {
        return upstreamTimeoutMs;
    }

    public void setUpstreamTimeoutMs(int upstreamTimeoutMs) {
        this.upstreamTimeoutMs = upstreamTimeoutMs;
    }

    public int getKlineUpstreamTimeoutMs() {
        return klineUpstreamTimeoutMs;
    }

    public void setKlineUpstreamTimeoutMs(int klineUpstreamTimeoutMs) {
        this.klineUpstreamTimeoutMs = klineUpstreamTimeoutMs;
    }

    public int getKlineCacheSeconds() {
        return klineCacheSeconds;
    }

    public void setKlineCacheSeconds(int klineCacheSeconds) {
        this.klineCacheSeconds = klineCacheSeconds;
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

    public String getTimezone() {
        return timezone;
    }

    public void setTimezone(String timezone) {
        this.timezone = timezone;
    }
}
