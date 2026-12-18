package com.stockbuddy.core.quote.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Request coalescing for quote lookups ({@code sb2:flight:quote:{digest}}).
 *
 * <p>One leader per batch digest calls the upstream; concurrent callers wait briefly for
 * the leader to publish the cache entries instead of hammering the provider. If Redis is
 * unavailable every caller becomes a leader — correctness is preserved, only coalescing
 * is lost.
 */
@Component
public class QuoteFlightGuard {

    private static final Logger log = LoggerFactory.getLogger(QuoteFlightGuard.class);
    private static final String FLIGHT_PREFIX = "sb2:flight:quote:";

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<Long> unlockScript;

    public QuoteFlightGuard(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
        this.unlockScript = new DefaultRedisScript<>();
        this.unlockScript.setLocation(new ClassPathResource("lua/flight_unlock.lua"));
        this.unlockScript.setResultType(Long.class);
    }

    public String newMemberId() {
        return UUID.randomUUID().toString();
    }

    public boolean acquire(String digest, String memberId, Duration ttl) {
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(FLIGHT_PREFIX + digest, memberId, ttl);
            return Boolean.TRUE.equals(acquired);
        } catch (RuntimeException ex) {
            log.debug("quote flight acquire failed, degrading to leader: {}", ex.toString());
            return true;
        }
    }

    public void release(String digest, String memberId) {
        try {
            redisTemplate.execute(unlockScript, List.of(FLIGHT_PREFIX + digest), memberId);
        } catch (RuntimeException ex) {
            log.debug("quote flight release failed: {}", ex.toString());
        }
    }
}
