package com.stockbuddy.core.service;

import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.PointLedgerView;
import com.stockbuddy.core.controller.dto.PointSummary;
import com.stockbuddy.core.domain.entity.AiTaskItem;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

@SpringBootTest
@ActiveProfiles("test")
class PointLedgerServiceTest {

    private static final AtomicLong USER_SEQ = new AtomicLong(700000);

    @Autowired
    private PointLedgerService pointLedgerService;

    @Autowired
    private AiTaskItemMapper taskItemMapper;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void newAccountReceivesWeeklyGrantAndChargeReducesBalance() {
        long userId = USER_SEQ.incrementAndGet();
        PointSummary summary = pointLedgerService.summary(userId);
        assertThat(summary.balance()).isEqualTo(200);
        assertThat(summary.periodStart()).isNotNull();

        int charged = pointLedgerService.charge(userId, 30, "batch-a", "charge:" + userId + ":1", false);
        assertThat(charged).isEqualTo(30);
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(170);

        List<PointLedgerView> ledger = pointLedgerService.recentLedger(userId, 20);
        assertThat(ledger).anyMatch(v -> "BATCH_CHARGE".equals(v.action()) && v.changePoints() == -30);
        assertThat(ledger).anyMatch(v -> "WEEKLY_GRANT".equals(v.action()));
    }

    @Test
    void insufficientPointsAreRejected() {
        long userId = USER_SEQ.incrementAndGet();
        BusinessException error = catchThrowableOfType(
                () -> pointLedgerService.charge(userId, 999, null, null, false), BusinessException.class);
        assertThat(error.errorCode()).isEqualTo(ErrorCode.INSUFFICIENT_POINTS);
    }

    @Test
    void byokChargesNothing() {
        long userId = USER_SEQ.incrementAndGet();
        int before = pointLedgerService.summary(userId).balance();
        int charged = pointLedgerService.charge(userId, 100, "batch-byok", "byok:" + userId, true);
        assertThat(charged).isZero();
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(before);
    }

    @Test
    void refundIsIdempotentAndNeverExceedsQuota() {
        long userId = USER_SEQ.incrementAndGet();
        AiTaskItem item = insertItem(userId, 10);
        pointLedgerService.charge(userId, 10, "batch-r", "charge:" + userId + ":r1", false);
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(190);

        boolean first = pointLedgerService.refundItemIdempotently(userId, item.getId(), 10, "refund:" + userId + ":r1");
        assertThat(first).isTrue();
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(200);

        boolean second = pointLedgerService.refundItemIdempotently(userId, item.getId(), 10, "refund:" + userId + ":r1");
        assertThat(second).isFalse();
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(200);

        long refundRows = pointLedgerService.recentLedger(userId, 20).stream()
                .filter(v -> "ITEM_REFUND".equals(v.action()))
                .count();
        assertThat(refundRows).isEqualTo(1);
    }

    @Test
    void refundIsCappedAtWeeklyLimit() {
        long userId = USER_SEQ.incrementAndGet();
        AiTaskItem item = insertItem(userId, 100);
        pointLedgerService.charge(userId, 50, "batch-cap", "charge:" + userId + ":cap", false);
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(150);

        boolean refunded = pointLedgerService.refundItemIdempotently(userId, item.getId(), 100, "refund:" + userId + ":cap");
        assertThat(refunded).isTrue();
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(200);
    }

    @Test
    void ledgerRecordsConversationAndTaskContext() {
        long userId = USER_SEQ.incrementAndGet();
        PointLedgerService.LedgerContext context = new PointLedgerService.LedgerContext(
                "问段永平", "中国平安", "A_SHARE", "1.601318", 12L, null, "中国平安 · 护城河");
        pointLedgerService.charge(userId, 1, "round-ctx", "ctx:" + userId, false,
                "JOB_CHARGE", "问段永平扣费 1 积分", context);

        PointLedgerView row = pointLedgerService.recentLedger(userId, 20).stream()
                .filter(v -> "JOB_CHARGE".equals(v.action()))
                .findFirst()
                .orElseThrow();
        assertThat(row.feature()).isEqualTo("问段永平");
        assertThat(row.stockName()).isEqualTo("中国平安");
        assertThat(row.market()).isEqualTo("A_SHARE");
        assertThat(row.secid()).isEqualTo("1.601318");
        assertThat(row.conversationId()).isEqualTo(12L);
        assertThat(row.contextTitle()).isEqualTo("中国平安 · 护城河");
        assertThat(row.taskId()).isNull();
    }

    private AiTaskItem insertItem(long userId, int unitPoints) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        AiTaskItem item = new AiTaskItem();
        item.setSubTaskId("sub-" + suffix);
        item.setBatchId("batch-" + suffix);
        item.setUserId(userId);
        item.setStockName("测试标的");
        item.setMarket("A_SHARE");
        item.setSecid("1.600000");
        item.setStatus("FAILED");
        item.setSingleflightRole("NONE");
        item.setCacheHit(0);
        item.setDegraded(0);
        item.setRepairAttempts(0);
        item.setUnitPoints(unitPoints);
        item.setRefunded(0);
        taskItemMapper.insert(item);
        return item;
    }
}
