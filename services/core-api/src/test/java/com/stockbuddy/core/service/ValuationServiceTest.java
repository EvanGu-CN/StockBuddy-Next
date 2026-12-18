package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.BatchView;
import com.stockbuddy.core.controller.dto.StockTarget;
import com.stockbuddy.core.controller.dto.ValuationBatchRequest;
import com.stockbuddy.core.domain.entity.AiOutboxEvent;
import com.stockbuddy.core.domain.mapper.AiOutboxEventMapper;
import com.stockbuddy.core.governance.ConcurrencySlotManager;
import com.stockbuddy.core.governance.SingleflightCoordinator;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

@SpringBootTest
@ActiveProfiles("test")
class ValuationServiceTest {

    private static final AtomicLong USER_SEQ = new AtomicLong(500000);
    private static final AtomicInteger SECID_SEQ = new AtomicInteger(100000);

    @Autowired
    private ValuationService valuationService;

    @Autowired
    private PointLedgerService pointLedgerService;

    @Autowired
    private AiOutboxEventMapper outboxMapper;

    @Autowired
    private SingleflightCoordinator singleflightCoordinator;

    @Autowired
    private ConcurrencySlotManager slotManager;

    @Autowired
    private ObjectMapper objectMapper;

    @Value("${stockbuddy.valuation.engine-version:v2.0.0}")
    private String engineVersion;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void firstBatchElectsLeadersAndChargesPoints() {
        long userId = USER_SEQ.incrementAndGet();
        ValuationBatchRequest request = new ValuationBatchRequest(List.of(
                target("A_SHARE", aSecid(), "A股标的"),
                target("HK_STOCK", hkSecid(), "港股标的")), "SITE");

        BatchView view = valuationService.createBatch(userId, request);

        assertThat(view.totalCount()).isEqualTo(2);
        assertThat(view.pointsCharged()).isEqualTo(2);
        assertThat(view.status()).isEqualTo("RUNNING");
        assertThat(view.items()).allMatch(item -> "LEADER".equals(item.singleflightRole()));
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(198);

        Long outboxCount = outboxMapper.selectCount(new LambdaQueryWrapper<AiOutboxEvent>()
                .eq(AiOutboxEvent::getAggregateId, view.batchId()));
        assertThat(outboxCount).isEqualTo(2);
    }

    @Test
    void secondBatchJoinsAsFollowersWithoutCharging() {
        long userId = USER_SEQ.incrementAndGet();
        String aSecid = aSecid();
        String hkSecid = hkSecid();
        ValuationBatchRequest request = new ValuationBatchRequest(List.of(
                target("A_SHARE", aSecid, "A股标的"),
                target("HK_STOCK", hkSecid, "港股标的")), "SITE");

        valuationService.createBatch(userId, request);
        BatchView second = valuationService.createBatch(userId, request);

        assertThat(second.items()).allMatch(item -> "FOLLOWER".equals(item.singleflightRole()));
        assertThat(second.pointsCharged()).isZero();
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(198);
    }

    @Test
    void rollbackReleasesLeaderLocksAndConcurrencySlot() {
        long userId = USER_SEQ.incrementAndGet();
        pointLedgerService.charge(userId, 199, "pre-charge", "pre-charge:" + userId, false);
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(1);

        String aSecid = aSecid();
        String hkSecid = hkSecid();
        ValuationBatchRequest request = new ValuationBatchRequest(List.of(
                target("A_SHARE", aSecid, "A股标的"),
                target("HK_STOCK", hkSecid, "港股标的")), "SITE");

        BusinessException error = catchThrowableOfType(
                () -> valuationService.createBatch(userId, request), BusinessException.class);

        assertThat(error.errorCode()).isEqualTo(ErrorCode.INSUFFICIENT_POINTS);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        assertThat(singleflightCoordinator.isLeaderLockHeld(engineVersion, "A_SHARE", aSecid, today)).isFalse();
        assertThat(singleflightCoordinator.isLeaderLockHeld(engineVersion, "HK_STOCK", hkSecid, today)).isFalse();
        assertThat(slotManager.current(userId)).isZero();
    }

    @Test
    void agentEvidenceModeIsForwardedToDispatchPayload() throws Exception {
        long userId = USER_SEQ.incrementAndGet();
        // O-01：批次显式选择 AGENT 时，派发消息必须带上 evidenceMode，Python 才知道走 tool loop
        ValuationBatchRequest request = new ValuationBatchRequest(
                List.of(target("A_SHARE", aSecid(), "A股标的")), "SITE", "QUICK", "AGENT");

        BatchView view = valuationService.createBatch(userId, request);

        AiOutboxEvent event = outboxMapper.selectOne(new LambdaQueryWrapper<AiOutboxEvent>()
                .eq(AiOutboxEvent::getAggregateId, view.batchId()));
        JsonNode payload = objectMapper.readTree(event.getPayloadJson());
        assertThat(payload.path("evidenceMode").asText()).isEqualTo("AGENT");
        assertThat(payload.path("valuationMode").asText()).isEqualTo("QUICK");
        // O-04：批次 trace 同时落在 ai_batches 与派发消息里
        assertThat(view.traceId()).isNotBlank();
        assertThat(payload.path("traceId").asText()).isEqualTo(view.traceId());
        assertThat(event.getTraceId()).isEqualTo(view.traceId());
    }

    @Test
    void unknownEvidenceModeIsRejectedBeforeAnyCharge() {
        long userId = USER_SEQ.incrementAndGet();
        ValuationBatchRequest request = new ValuationBatchRequest(
                List.of(target("A_SHARE", aSecid(), "A股标的")), "SITE", "COMPREHENSIVE", "SHELL");

        BusinessException error = catchThrowableOfType(
                () -> valuationService.createBatch(userId, request), BusinessException.class);

        assertThat(error.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(200);
    }

    @Test
    void followerRollbackDoesNotReleaseActiveLeaderLock() {
        long userA = USER_SEQ.incrementAndGet();
        long userB = USER_SEQ.incrementAndGet();
        pointLedgerService.charge(userB, 200, "drain", "drain:" + userB, false);
        assertThat(pointLedgerService.summary(userB).balance()).isZero();

        String sharedSecid = aSecid();
        String secondSecid = hkSecid();
        valuationService.createBatch(userA, new ValuationBatchRequest(
                List.of(target("A_SHARE", sharedSecid, "共享标")), "SITE"));

        ValuationBatchRequest userBRequest = new ValuationBatchRequest(List.of(
                target("A_SHARE", sharedSecid, "共享标"),
                target("HK_STOCK", secondSecid, "新标")), "SITE");
        BusinessException error = catchThrowableOfType(
                () -> valuationService.createBatch(userB, userBRequest), BusinessException.class);

        assertThat(error.errorCode()).isEqualTo(ErrorCode.INSUFFICIENT_POINTS);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        String modeKey = SingleflightCoordinator.modeKey("COMPREHENSIVE", "PIPELINE");
        assertThat(singleflightCoordinator.isLeaderLockHeld(
                engineVersion, modeKey, "A_SHARE", sharedSecid, today)).isTrue();
        assertThat(singleflightCoordinator.isLeaderLockHeld(
                engineVersion, modeKey, "HK_STOCK", secondSecid, today)).isFalse();
        assertThat(singleflightCoordinator.releaseAndPopFollowers(
                engineVersion, modeKey, "A_SHARE", sharedSecid, today)).isEmpty();
        assertThat(slotManager.current(userB)).isZero();
    }

    @Test
    void quickAndComprehensiveUseIsolatedSingleflightKeys() {
        long userA = USER_SEQ.incrementAndGet();
        long userB = USER_SEQ.incrementAndGet();
        String secid = aSecid();

        BatchView quick = valuationService.createBatch(userA, new ValuationBatchRequest(
                List.of(target("A_SHARE", secid, "模式隔离标")), "SITE", "QUICK", "PIPELINE"));
        BatchView comprehensive = valuationService.createBatch(userB, new ValuationBatchRequest(
                List.of(target("A_SHARE", secid, "模式隔离标")), "SITE", "COMPREHENSIVE", "AGENT"));

        assertThat(quick.items().get(0).singleflightRole()).isEqualTo("LEADER");
        assertThat(comprehensive.items().get(0).singleflightRole()).isEqualTo("LEADER");
    }

    private StockTarget target(String market, String secid, String name) {
        return new StockTarget(market, secid, name, null);
    }

    private String aSecid() {
        int n = 600000 + Math.abs(SECID_SEQ.incrementAndGet() % 300000);
        return "1." + n;
    }

    private String hkSecid() {
        int n = 10000 + Math.abs(SECID_SEQ.incrementAndGet() % 80000);
        return "116." + n;
    }
}
