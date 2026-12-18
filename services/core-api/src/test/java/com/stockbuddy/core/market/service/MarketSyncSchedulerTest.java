package com.stockbuddy.core.market.service;

import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.market.client.MarketUpstreamGateway;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = "stockbuddy.market.enabled=true")
class MarketSyncSchedulerTest {

    @Autowired
    private MarketSyncScheduler scheduler;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @MockBean
    private MarketUpstreamGateway marketUpstreamGateway;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @BeforeEach
    void clearState() {
        reset(marketUpstreamGateway);
        Set<String> keys = redisTemplate.keys("sb2:mkt:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    @Test
    void aLockHeldElsewhereSkipsTheRound() {
        redisTemplate.opsForValue().set("sb2:mkt:lock:sync", "other-instance", Duration.ofSeconds(60));

        assertThat(scheduler.withLock(() -> {
            throw new IllegalStateException("must not run");
        })).isFalse();
    }

    @Test
    void aFailingTaskIsSwallowedAndTheLockIsReleased() {
        assertThat(scheduler.withLock(() -> {
            throw new IllegalStateException("boom");
        })).isTrue();

        assertThat(redisTemplate.opsForValue().get("sb2:mkt:lock:sync")).isNull();
        assertThat(scheduler.withLock(() -> {
        })).isTrue();
    }

    @Test
    void anUpstreamOutageNeverBreaksTheSchedulerThread() {
        when(marketUpstreamGateway.indices(any()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "all sources down"));
        when(marketUpstreamGateway.breadth(anyString()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "all sources down"));
        when(marketUpstreamGateway.sectors(anyInt()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "all sources down"));
        when(marketUpstreamGateway.indexValuation(anyString(), anyInt()))
                .thenThrow(new BusinessException(ErrorCode.UPSTREAM_ERROR, "all sources down"));

        assertThatCode(scheduler::syncSnapshots).doesNotThrowAnyException();
        assertThatCode(scheduler::syncValuations).doesNotThrowAnyException();
    }

    @Test
    void aSuccessfulRoundWritesSnapshotsAndReleasesTheLock() {
        when(marketUpstreamGateway.indices(any())).thenReturn(List.of());
        when(marketUpstreamGateway.breadth(anyString()))
                .thenReturn(new MarketUpstreamGateway.BreadthUpstream("EASTMONEY",
                        "2026-12-05T10:00:00+08:00", "2026-12-04", 250, 130, 115, 5, 0, 37, 57,
                        "PAGE_BINARY_SEARCH", null));
        when(marketUpstreamGateway.sectors(anyInt()))
                .thenReturn(new MarketUpstreamGateway.SectorUpstream("EASTMONEY",
                        "2026-12-05T10:00:00+08:00", null, List.of(), List.of(), List.of()));

        scheduler.syncSnapshots();

        assertThat(redisTemplate.opsForValue().get("sb2:mkt:lock:sync")).isNull();
        assertThat(redisTemplate.opsForValue().get("sb2:mkt:last:breadth")).isNotNull();
    }
}
