package com.stockbuddy.core.quote.service;

import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.StockView;
import com.stockbuddy.core.governance.RedisLuaRateLimiter;
import com.stockbuddy.core.quote.client.QuoteUpstreamGateway;
import com.stockbuddy.core.quote.config.QuoteProperties;
import com.stockbuddy.core.quote.domain.QuoteBatch;
import com.stockbuddy.core.quote.domain.QuoteSnapshot;
import com.stockbuddy.core.quote.domain.QuoteTarget;
import com.stockbuddy.core.service.WatchlistService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Quote aggregation for the public API.
 *
 * <pre>
 * Redis hit ──▶ return (stale=false)
 * Redis miss ─▶ singleflight leader ─▶ Python /internal/v1/quotes/batch (Tencent → Eastmoney)
 *                └─ followers wait for the leader's cache write
 * upstream down ─▶ last known good snapshot (stale=true)
 *                └─ nothing cached ─▶ null fields + sourceHealth=DOWN (never 500, never 0)
 * </pre>
 *
 * Quotes live only in Redis — they are never written to business tables.
 */
@Service
public class QuoteService {

    private static final Logger log = LoggerFactory.getLogger(QuoteService.class);
    private static final String SOURCE_PRIMARY = "TENCENT";
    private static final String REFRESH_KEY_PREFIX = "sb2:q:refresh:";
    private static final long FOLLOWER_POLL_MILLIS = 40L;

    private final QuoteCache cache;
    private final QuoteFlightGuard flightGuard;
    private final QuoteUpstreamGateway upstreamGateway;
    private final MarketSession marketSession;
    private final QuoteProperties properties;
    private final RedisLuaRateLimiter rateLimiter;
    private final WatchlistService watchlistService;

    public QuoteService(QuoteCache cache,
                        QuoteFlightGuard flightGuard,
                        QuoteUpstreamGateway upstreamGateway,
                        MarketSession marketSession,
                        QuoteProperties properties,
                        RedisLuaRateLimiter rateLimiter,
                        WatchlistService watchlistService) {
        this.cache = cache;
        this.flightGuard = flightGuard;
        this.upstreamGateway = upstreamGateway;
        this.marketSession = marketSession;
        this.properties = properties;
        this.rateLimiter = rateLimiter;
        this.watchlistService = watchlistService;
    }

    public QuoteBatch quotes(List<QuoteTarget> targets) {
        List<QuoteTarget> requested = QuoteTarget.distinct(targets, properties.getMaxTargets());
        return resolve(requested);
    }

    /**
     * Forces a refresh (cache bypass) for the user, throttled by a Redis Lua window.
     * Without explicit targets the user's whole watchlist is refreshed.
     */
    public QuoteBatch refresh(Long userId, List<QuoteTarget> targets) {
        if (!rateLimiter.tryAcquire(REFRESH_KEY_PREFIX + userId,
                properties.getRefreshLimit(), properties.refreshWindow())) {
            throw new BusinessException(ErrorCode.RATE_LIMITED, "行情刷新过于频繁，请稍后再试");
        }
        List<QuoteTarget> requested = targets == null || targets.isEmpty()
                ? watchlistTargets(userId)
                : targets;
        List<QuoteTarget> normalized = QuoteTarget.distinct(requested, properties.getMaxTargets());
        for (QuoteTarget target : normalized) {
            cache.evict(target.market(), target.secid());
        }
        return resolve(normalized);
    }

    private List<QuoteTarget> watchlistTargets(Long userId) {
        List<QuoteTarget> targets = new ArrayList<>();
        for (StockView stock : watchlistService.list(userId)) {
            if (stock.market() != null && stock.secid() != null) {
                targets.add(QuoteTarget.of(stock.market(), stock.secid()));
            }
        }
        return targets;
    }

    private QuoteBatch resolve(List<QuoteTarget> targets) {
        String now = marketSession.now().toString();
        if (targets.isEmpty()) {
            return new QuoteBatch(List.of(), QuoteBatch.HEALTH_DOWN, now);
        }

        Map<String, QuoteSnapshot> resolved = new LinkedHashMap<>();
        List<QuoteTarget> missing = new ArrayList<>();
        for (QuoteTarget target : targets) {
            Optional<QuoteSnapshot> cached = cache.get(target.market(), target.secid());
            if (cached.isPresent()) {
                resolved.put(target.key(), cached.get());
            } else {
                missing.add(target);
            }
        }

        if (!missing.isEmpty()) {
            loadMissing(missing, resolved);
        }

        List<QuoteSnapshot> items = new ArrayList<>(targets.size());
        for (QuoteTarget target : targets) {
            items.add(resolved.getOrDefault(target.key(), QuoteSnapshot.unavailable(target, now)));
        }
        return new QuoteBatch(List.copyOf(items), health(items), latestAsOf(items, now));
    }

    /**
     * Singleflight + degradation. Only the leader touches the upstream; followers poll the
     * cache and fall back to last-known-good instead of hammering the provider.
     */
    private void loadMissing(List<QuoteTarget> missing, Map<String, QuoteSnapshot> resolved) {
        String digest = digest(missing);
        String memberId = flightGuard.newMemberId();
        boolean leader = flightGuard.acquire(digest, memberId, properties.flightTtl());

        if (leader) {
            try {
                List<QuoteSnapshot> fetched = upstreamGateway.fetch(missing);
                for (QuoteSnapshot snapshot : fetched) {
                    if (snapshot.market() == null || snapshot.secid() == null || !snapshot.priced()) {
                        continue;
                    }
                    cache.put(snapshot);
                    cache.putLastGood(snapshot);
                    resolved.put(snapshot.market() + ":" + snapshot.secid(), snapshot);
                }
            } catch (RuntimeException ex) {
                // upstream (or the breaker) failed: degrade below, never propagate as 500
                log.warn("quote upstream unavailable, degrading: {}", ex.toString());
            } finally {
                flightGuard.release(digest, memberId);
            }
        } else {
            awaitLeader(missing, resolved);
        }

        for (QuoteTarget target : missing) {
            if (resolved.containsKey(target.key())) {
                continue;
            }
            Optional<QuoteSnapshot> lastGood = cache.getLastGood(target.market(), target.secid());
            resolved.put(target.key(), lastGood.map(QuoteSnapshot::asStale)
                    .orElseGet(() -> QuoteSnapshot.unavailable(target, marketSession.now().toString())));
        }
    }

    private void awaitLeader(List<QuoteTarget> missing, Map<String, QuoteSnapshot> resolved) {
        long deadline = System.currentTimeMillis() + properties.getFollowerWaitMs();
        while (System.currentTimeMillis() < deadline) {
            boolean allResolved = true;
            for (QuoteTarget target : missing) {
                if (resolved.containsKey(target.key())) {
                    continue;
                }
                Optional<QuoteSnapshot> cached = cache.get(target.market(), target.secid());
                if (cached.isPresent()) {
                    resolved.put(target.key(), cached.get());
                } else {
                    allResolved = false;
                }
            }
            if (allResolved) {
                return;
            }
            try {
                Thread.sleep(FOLLOWER_POLL_MILLIS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private String health(List<QuoteSnapshot> items) {
        long priced = items.stream().filter(QuoteSnapshot::priced).count();
        if (priced == 0) {
            return QuoteBatch.HEALTH_DOWN;
        }
        if (priced < items.size()) {
            return QuoteBatch.HEALTH_DEGRADED;
        }
        boolean degraded = items.stream().anyMatch(snapshot ->
                snapshot.stale()
                        || snapshot.error() != null
                        || (snapshot.source() != null && !SOURCE_PRIMARY.equals(snapshot.source())));
        return degraded ? QuoteBatch.HEALTH_DEGRADED : QuoteBatch.HEALTH_OK;
    }

    private String latestAsOf(List<QuoteSnapshot> items, String fallback) {
        String latest = null;
        for (QuoteSnapshot snapshot : items) {
            String asOf = snapshot.asOf();
            if (asOf != null && (latest == null || asOf.compareTo(latest) > 0)) {
                latest = asOf;
            }
        }
        return latest == null ? fallback : latest;
    }

    private String digest(List<QuoteTarget> targets) {
        StringBuilder builder = new StringBuilder();
        targets.stream().map(QuoteTarget::key).sorted().forEach(key -> builder.append(key).append('|'));
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(builder.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 12);
        } catch (NoSuchAlgorithmException ex) {
            return Integer.toHexString(builder.toString().hashCode());
        }
    }
}
