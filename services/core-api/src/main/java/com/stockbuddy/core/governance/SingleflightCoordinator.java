package com.stockbuddy.core.governance;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Distributed singleflight: one leader burns tokens for (modeKey, market, secid, day) while
 * followers attach and later clone the leader's result. Also owns the semantic cache.
 */
@Component
public class SingleflightCoordinator {

    public enum Role {
        LEADER, FOLLOWER
    }

    public record FlightDecision(Role role, String cacheKey) {
    }

    public static final String DEFAULT_MODE_KEY = "COMPREHENSIVE:PIPELINE";
    private static final String CACHE_PREFIX = "sb2:val:cache:";
    private static final String FLIGHT_PREFIX = "sb2:sf:";

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<Long> flightAcquireScript;
    private final DefaultRedisScript<List> flightPopScript;
    private final DefaultRedisScript<Long> flightUnlockScript;

    public SingleflightCoordinator(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
        this.flightAcquireScript = new DefaultRedisScript<>();
        this.flightAcquireScript.setLocation(new ClassPathResource("lua/flight_acquire.lua"));
        this.flightAcquireScript.setResultType(Long.class);
        this.flightPopScript = new DefaultRedisScript<>();
        this.flightPopScript.setLocation(new ClassPathResource("lua/flight_pop.lua"));
        this.flightPopScript.setResultType(List.class);
        this.flightUnlockScript = new DefaultRedisScript<>();
        this.flightUnlockScript.setLocation(new ClassPathResource("lua/flight_unlock.lua"));
        this.flightUnlockScript.setResultType(Long.class);
    }

    public static String modeKey(String valuationMode, String evidenceMode) {
        String val = (valuationMode == null || valuationMode.isBlank())
                ? "COMPREHENSIVE"
                : valuationMode.trim().toUpperCase(Locale.ROOT);
        String ev = (evidenceMode == null || evidenceMode.isBlank())
                ? "PIPELINE"
                : evidenceMode.trim().toUpperCase(Locale.ROOT);
        return val + ":" + ev;
    }

    public Optional<String> getCachedValuation(String engineVersion, String market, String secid, LocalDate asOf) {
        return getCachedValuation(engineVersion, DEFAULT_MODE_KEY, market, secid, asOf);
    }

    public Optional<String> getCachedValuation(String engineVersion, String modeKey,
                                               String market, String secid, LocalDate asOf) {
        String value = redisTemplate.opsForValue().get(cacheKey(engineVersion, modeKey, market, secid, asOf));
        return value == null ? Optional.empty() : Optional.of(value);
    }

    public void putCachedValuation(String engineVersion, String market, String secid, LocalDate asOf,
                                   String payloadJson, Duration ttl) {
        putCachedValuation(engineVersion, DEFAULT_MODE_KEY, market, secid, asOf, payloadJson, ttl);
    }

    public void putCachedValuation(String engineVersion, String modeKey, String market, String secid,
                                   LocalDate asOf, String payloadJson, Duration ttl) {
        redisTemplate.opsForValue().set(cacheKey(engineVersion, modeKey, market, secid, asOf), payloadJson, ttl);
    }

    public FlightDecision acquireOrJoin(String engineVersion, String market, String secid, LocalDate asOf,
                                        String memberId, Duration ttl) {
        return acquireOrJoin(engineVersion, DEFAULT_MODE_KEY, market, secid, asOf, memberId, ttl);
    }

    public FlightDecision acquireOrJoin(String engineVersion, String modeKey, String market, String secid,
                                        LocalDate asOf, String memberId, Duration ttl) {
        long ttlMs = ttl == null ? 600_000L : Math.max(1L, ttl.toMillis());
        Long acquired = redisTemplate.execute(flightAcquireScript,
                List.of(leaderKey(engineVersion, modeKey, market, secid, asOf),
                        followersKey(engineVersion, modeKey, market, secid, asOf)),
                memberId, String.valueOf(ttlMs));
        Role role = Long.valueOf(1L).equals(acquired) ? Role.LEADER : Role.FOLLOWER;
        return new FlightDecision(role, cacheKey(engineVersion, modeKey, market, secid, asOf));
    }

    /**
     * Releases the leader lock and atomically pops all waiting followers.
     */
    public List<String> releaseAndPopFollowers(String engineVersion, String market, String secid, LocalDate asOf) {
        return releaseAndPopFollowers(engineVersion, DEFAULT_MODE_KEY, market, secid, asOf);
    }

    @SuppressWarnings("unchecked")
    public List<String> releaseAndPopFollowers(String engineVersion, String modeKey,
                                               String market, String secid, LocalDate asOf) {
        List<Object> members = redisTemplate.execute(flightPopScript,
                List.of(leaderKey(engineVersion, modeKey, market, secid, asOf),
                        followersKey(engineVersion, modeKey, market, secid, asOf)));
        if (members == null) {
            return List.of();
        }
        return members.stream().map(String::valueOf).toList();
    }

    /**
     * Releases the leader lock only if {@code ownerMemberId} still owns it.
     */
    public boolean releaseLeaderIfOwner(String engineVersion, String modeKey, String market, String secid,
                                        LocalDate asOf, String ownerMemberId) {
        Long released = redisTemplate.execute(flightUnlockScript,
                List.of(leaderKey(engineVersion, modeKey, market, secid, asOf)), ownerMemberId);
        return Long.valueOf(1L).equals(released);
    }

    public void removeFollower(String engineVersion, String modeKey, String market, String secid,
                               LocalDate asOf, String memberId) {
        redisTemplate.opsForSet().remove(followersKey(engineVersion, modeKey, market, secid, asOf), memberId);
    }

    public void releaseLock(String engineVersion, String market, String secid, LocalDate asOf) {
        releaseLock(engineVersion, DEFAULT_MODE_KEY, market, secid, asOf);
    }

    public void releaseLock(String engineVersion, String modeKey, String market, String secid, LocalDate asOf) {
        redisTemplate.delete(List.of(leaderKey(engineVersion, modeKey, market, secid, asOf),
                followersKey(engineVersion, modeKey, market, secid, asOf)));
    }

    public boolean isLeaderLockHeld(String engineVersion, String market, String secid, LocalDate asOf) {
        return isLeaderLockHeld(engineVersion, DEFAULT_MODE_KEY, market, secid, asOf);
    }

    public boolean isLeaderLockHeld(String engineVersion, String modeKey,
                                    String market, String secid, LocalDate asOf) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(leaderKey(engineVersion, modeKey, market, secid, asOf)));
    }

    private String cacheKey(String engineVersion, String modeKey, String market, String secid, LocalDate asOf) {
        return CACHE_PREFIX + engineVersion + ":" + normalizeModeKey(modeKey)
                + ":" + market + ":" + secid + ":" + date(asOf);
    }

    private String leaderKey(String engineVersion, String modeKey, String market, String secid, LocalDate asOf) {
        return flightBase(engineVersion, modeKey, market, secid, asOf) + ":leader";
    }

    private String followersKey(String engineVersion, String modeKey, String market, String secid, LocalDate asOf) {
        return flightBase(engineVersion, modeKey, market, secid, asOf) + ":followers";
    }

    private String flightBase(String engineVersion, String modeKey, String market, String secid, LocalDate asOf) {
        return FLIGHT_PREFIX + engineVersion + ":" + normalizeModeKey(modeKey)
                + ":" + market + ":" + secid + ":" + date(asOf);
    }

    private String normalizeModeKey(String modeKey) {
        return (modeKey == null || modeKey.isBlank()) ? DEFAULT_MODE_KEY : modeKey;
    }

    private String date(LocalDate asOf) {
        return asOf.format(DateTimeFormatter.ISO_LOCAL_DATE);
    }
}
