package com.stockbuddy.core.governance;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Per-user concurrency slot control backed by atomic Lua counters.
 */
@Component
public class ConcurrencySlotManager {

    private static final String KEY_PREFIX = "sb2:slot:";

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<Long> acquireScript;
    private final DefaultRedisScript<Long> releaseScript;

    public ConcurrencySlotManager(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
        this.acquireScript = new DefaultRedisScript<>();
        this.acquireScript.setLocation(new ClassPathResource("lua/slot_acquire.lua"));
        this.acquireScript.setResultType(Long.class);
        this.releaseScript = new DefaultRedisScript<>();
        this.releaseScript.setLocation(new ClassPathResource("lua/slot_release.lua"));
        this.releaseScript.setResultType(Long.class);
    }

    public boolean tryAcquire(Long userId, int maxSlots, Duration ttl) {
        Long result = redisTemplate.execute(acquireScript, List.of(key(userId)),
                String.valueOf(maxSlots), String.valueOf(Math.max(1, ttl.getSeconds())));
        return result != null && result == 1L;
    }

    public void release(Long userId) {
        redisTemplate.execute(releaseScript, List.of(key(userId)));
    }

    public int current(Long userId) {
        String value = redisTemplate.opsForValue().get(key(userId));
        return value == null ? 0 : Integer.parseInt(value);
    }

    private String key(Long userId) {
        return KEY_PREFIX + userId;
    }
}
