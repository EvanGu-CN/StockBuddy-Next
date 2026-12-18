package com.stockbuddy.core.governance;

import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
class SingleflightCoordinatorTest {

    @Autowired
    private SingleflightCoordinator coordinator;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void fiveConcurrentCallersElectOneLeaderAndFourFollowers() throws Exception {
        String engineVersion = "sf-test-" + UUID.randomUUID();
        String secid = "1.600519";
        LocalDate asOf = LocalDate.now();
        int callers = 5;

        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < callers; i++) {
                String member = "member-" + i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return coordinator.acquireOrJoin(engineVersion, "A_SHARE", secid, asOf, member,
                            Duration.ofMinutes(5)).role().name();
                }));
            }
            start.countDown();
            List<String> roles = new ArrayList<>();
            for (Future<String> future : futures) {
                roles.add(future.get());
            }
            assertThat(roles).filteredOn("LEADER"::equals).hasSize(1);
            assertThat(roles).filteredOn("FOLLOWER"::equals).hasSize(4);
        } finally {
            pool.shutdownNow();
        }

        assertThat(coordinator.isLeaderLockHeld(engineVersion, "A_SHARE", secid, asOf)).isTrue();
        List<String> followers = coordinator.releaseAndPopFollowers(engineVersion, "A_SHARE", secid, asOf);
        assertThat(followers).hasSize(4);
        assertThat(coordinator.isLeaderLockHeld(engineVersion, "A_SHARE", secid, asOf)).isFalse();

        String nextRole = coordinator.acquireOrJoin(engineVersion, "A_SHARE", secid, asOf, "member-next",
                Duration.ofMinutes(5)).role().name();
        assertThat(nextRole).isEqualTo("LEADER");
    }

    @Test
    void releaseLeaderIfOwnerDoesNotDeleteAnotherOwnersLock() {
        String engineVersion = "sf-owner-" + UUID.randomUUID();
        String modeKey = "COMPREHENSIVE:AGENT";
        String secid = "1.601318";
        LocalDate asOf = LocalDate.now();

        SingleflightCoordinator.FlightDecision leader = coordinator.acquireOrJoin(
                engineVersion, modeKey, "A_SHARE", secid, asOf, "owner-1", Duration.ofMinutes(5));
        assertThat(leader.role()).isEqualTo(SingleflightCoordinator.Role.LEADER);

        assertThat(coordinator.releaseLeaderIfOwner(
                engineVersion, modeKey, "A_SHARE", secid, asOf, "other-owner")).isFalse();
        assertThat(coordinator.isLeaderLockHeld(engineVersion, modeKey, "A_SHARE", secid, asOf)).isTrue();

        assertThat(coordinator.releaseLeaderIfOwner(
                engineVersion, modeKey, "A_SHARE", secid, asOf, "owner-1")).isTrue();
        assertThat(coordinator.isLeaderLockHeld(engineVersion, modeKey, "A_SHARE", secid, asOf)).isFalse();
    }

    @Test
    void differentModesUseIsolatedKeys() {
        String engineVersion = "sf-mode-" + UUID.randomUUID();
        String secid = "1.600036";
        LocalDate asOf = LocalDate.now();

        var quick = coordinator.acquireOrJoin(
                engineVersion, "QUICK:PIPELINE", "A_SHARE", secid, asOf, "m1", Duration.ofMinutes(5));
        var comprehensive = coordinator.acquireOrJoin(
                engineVersion, "COMPREHENSIVE:AGENT", "A_SHARE", secid, asOf, "m2", Duration.ofMinutes(5));

        assertThat(quick.role()).isEqualTo(SingleflightCoordinator.Role.LEADER);
        assertThat(comprehensive.role()).isEqualTo(SingleflightCoordinator.Role.LEADER);
        assertThat(quick.cacheKey()).isNotEqualTo(comprehensive.cacheKey());
    }

    @Test
    void concurrentAcquireAndReleaseLeavesNoOrphanedFollowers() throws Exception {
        String engineVersion = "sf-race-" + UUID.randomUUID();
        String modeKey = "COMPREHENSIVE:PIPELINE";
        String secid = "1.600519";
        LocalDate asOf = LocalDate.now();
        int rounds = 20;
        int callersPerRound = 6;

        ExecutorService pool = Executors.newFixedThreadPool(callersPerRound + 1);
        try {
            for (int r = 0; r < rounds; r++) {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<String>> acquireFutures = new ArrayList<>();
                for (int i = 0; i < callersPerRound; i++) {
                    String member = "r" + r + "-m" + i;
                    acquireFutures.add(pool.submit(() -> {
                        start.await();
                        return coordinator.acquireOrJoin(engineVersion, modeKey, "A_SHARE", secid, asOf,
                                member, Duration.ofMinutes(5)).role().name();
                    }));
                }
                Future<List<String>> releaseFuture = pool.submit(() -> {
                    start.await();
                    return coordinator.releaseAndPopFollowers(engineVersion, modeKey, "A_SHARE", secid, asOf);
                });

                start.countDown();
                List<String> roles = new ArrayList<>();
                for (Future<String> future : acquireFutures) {
                    roles.add(future.get());
                }
                List<String> poppedMidRound = releaseFuture.get();
                List<String> poppedEndRound = coordinator.releaseAndPopFollowers(
                        engineVersion, modeKey, "A_SHARE", secid, asOf);

                long leaderCount = roles.stream().filter("LEADER"::equals).count();
                long followerCount = roles.stream().filter("FOLLOWER"::equals).count();
                assertThat(leaderCount).isGreaterThanOrEqualTo(1);
                assertThat(leaderCount + followerCount).isEqualTo(callersPerRound);
                assertThat((long) poppedMidRound.size() + poppedEndRound.size()).isEqualTo(followerCount);
                assertThat(coordinator.isLeaderLockHeld(engineVersion, modeKey, "A_SHARE", secid, asOf)).isFalse();
            }
            assertThat(coordinator.releaseAndPopFollowers(engineVersion, modeKey, "A_SHARE", secid, asOf))
                    .isEmpty();
        } finally {
            pool.shutdownNow();
        }
    }
}
