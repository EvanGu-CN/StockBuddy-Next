package com.stockbuddy.core.governance;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Fixed-window rate limiting implemented atomically in Lua.
 */
@Component
public class RedisLuaRateLimiter {

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<Long> rateLimitScript;

    public RedisLuaRateLimiter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
        this.rateLimitScript = new DefaultRedisScript<>();
        this.rateLimitScript.setLocation(new ClassPathResource("lua/rate_limit.lua"));
        this.rateLimitScript.setResultType(Long.class);
    }

    public boolean tryAcquire(String key, int limit, Duration window) {
        Long result = redisTemplate.execute(rateLimitScript, List.of(key),
                String.valueOf(limit), String.valueOf(Math.max(1, window.getSeconds())));
        return result != null && result == 1L;
    }
}
