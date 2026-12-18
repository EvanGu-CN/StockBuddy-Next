package com.stockbuddy.core.governance;

import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
class RedisGovernanceTest {

    @Autowired
    private RedisLuaRateLimiter rateLimiter;

    @Autowired
    private ConcurrencySlotManager slotManager;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void rateLimitRejectsRequestsBeyondLimit() {
        String key = "test:rate:" + UUID.randomUUID();
        assertThat(rateLimiter.tryAcquire(key, 3, Duration.ofSeconds(60))).isTrue();
        assertThat(rateLimiter.tryAcquire(key, 3, Duration.ofSeconds(60))).isTrue();
        assertThat(rateLimiter.tryAcquire(key, 3, Duration.ofSeconds(60))).isTrue();
        assertThat(rateLimiter.tryAcquire(key, 3, Duration.ofSeconds(60))).isFalse();
    }

    @Test
    void concurrencySlotsAreAcquiredAndReleased() {
        long userId = 800000 + Math.abs(UUID.randomUUID().hashCode() % 100000);
        assertThat(slotManager.tryAcquire(userId, 2, Duration.ofSeconds(60))).isTrue();
        assertThat(slotManager.tryAcquire(userId, 2, Duration.ofSeconds(60))).isTrue();
        assertThat(slotManager.tryAcquire(userId, 2, Duration.ofSeconds(60))).isFalse();
        assertThat(slotManager.current(userId)).isEqualTo(2);

        slotManager.release(userId);
        assertThat(slotManager.current(userId)).isEqualTo(1);
        assertThat(slotManager.tryAcquire(userId, 2, Duration.ofSeconds(60))).isTrue();

        slotManager.release(userId);
        slotManager.release(userId);
        assertThat(slotManager.current(userId)).isZero();
    }
}
