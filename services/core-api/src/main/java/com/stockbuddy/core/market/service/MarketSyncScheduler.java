package com.stockbuddy.core.market.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.UUID;

/**
 * Scheduled refresh of the public market snapshots.
 *
 * <p>Both jobs are guarded by the Redis lock {@code sb2:mkt:lock:sync}, so a multi-instance
 * deployment writes each snapshot once. A source failure is logged and swallowed: the persisted
 * snapshot and the last-good cache keep serving, and the page shows the degradation explicitly.
 */
@Service
public class MarketSyncScheduler {

    private static final Logger log = LoggerFactory.getLogger(MarketSyncScheduler.class);
    private static final String LOCK_KEY = "sb2:mkt:lock:sync";
    private static final DefaultRedisScript<Long> UNLOCK = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then"
                    + " return redis.call('del', KEYS[1]) else return 0 end", Long.class);

    private final MarketService marketService;
    private final StringRedisTemplate redisTemplate;

    @Value("${stockbuddy.market.enabled:true}")
    private boolean enabled;

    @Value("${stockbuddy.market.lock-seconds:240}")
    private long lockSeconds;

    public MarketSyncScheduler(MarketService marketService, StringRedisTemplate redisTemplate) {
        this.marketService = marketService;
        this.redisTemplate = redisTemplate;
    }

    @Scheduled(initialDelayString = "${stockbuddy.market.sync-initial-delay-ms:30000}",
            fixedDelayString = "${stockbuddy.market.sync-interval-ms:300000}")
    public void syncSnapshots() {
        withLock(() -> {
            marketService.syncIndices();
            marketService.syncBreadth();
            marketService.syncSectors();
        });
    }

    @Scheduled(initialDelayString = "${stockbuddy.market.sync-initial-delay-ms:30000}",
            fixedDelayString = "${stockbuddy.market.valuation-sync-interval-ms:3600000}")
    public void syncValuations() {
        withLock(marketService::syncValuations);
    }

    /** @return true when this instance ran the task, false when the lock was held elsewhere. */
    boolean withLock(Runnable task) {
        if (!enabled) {
            return false;
        }
        String token = UUID.randomUUID().toString();
        boolean acquired;
        try {
            acquired = Boolean.TRUE.equals(redisTemplate.opsForValue()
                    .setIfAbsent(LOCK_KEY, token, Duration.ofSeconds(lockSeconds)));
        } catch (RuntimeException ex) {
            log.warn("market sync lock unavailable, skipping this round: {}", ex.toString());
            return false;
        }
        if (!acquired) {
            log.debug("market sync already running elsewhere");
            return false;
        }
        try {
            task.run();
            return true;
        } catch (RuntimeException ex) {
            // a failing source must never break the scheduler thread
            log.warn("market sync failed: {}", ex.toString());
            return true;
        } finally {
            try {
                redisTemplate.execute(UNLOCK, java.util.List.of(LOCK_KEY), token);
            } catch (RuntimeException ex) {
                log.debug("market sync unlock failed: {}", ex.toString());
            }
        }
    }
}
