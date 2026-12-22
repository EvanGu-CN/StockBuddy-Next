package com.stockbuddy.core.service;

import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.PriceHistoryView;
import com.stockbuddy.core.controller.dto.StockUpsertRequest;
import com.stockbuddy.core.controller.dto.StockView;
import com.stockbuddy.core.domain.engine.AllocationPlanCalculator;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

@SpringBootTest
@ActiveProfiles("test")
class WatchlistServiceTest {

    private static final AtomicInteger SECID_SEQ = new AtomicInteger(100000);
    private static final AtomicLong USER_SEQ = new AtomicLong(900000);

    @Autowired
    private WatchlistService watchlistService;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void aShareAndHkAreIndependentEntities() {
        long userId = USER_SEQ.incrementAndGet();
        StockView a = watchlistService.create(userId, request("腾讯控股", "A_SHARE", aSecid(), 4, 3,
                bd(400), bd(380), bd(360), bd(340), null, bd(460), bd(480), bd(500)));
        StockView hk = watchlistService.create(userId, request("腾讯控股", "HK_STOCK", hkSecid(), 4, 3,
                bd(400), bd(380), bd(360), bd(340), null, bd(460), bd(480), bd(500)));

        assertThat(a.id()).isNotEqualTo(hk.id());
        assertThat(a.currency()).isEqualTo("CNY");
        assertThat(hk.currency()).isEqualTo("HKD");
        assertThat(watchlistService.list(userId)).hasSize(2);
    }

    @Test
    void marketAndSecidMustMatch() {
        long userId = USER_SEQ.incrementAndGet();
        BusinessException aError = catchThrowableOfType(() ->
                        watchlistService.create(userId, request("错配", "A_SHARE", "116.00700", 1, 1,
                                bd(10), null, null, null, null, bd(20), null, null)),
                BusinessException.class);
        assertThat(aError.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);

        BusinessException hkError = catchThrowableOfType(() ->
                        watchlistService.create(userId, request("错配", "HK_STOCK", "1.600519", 1, 1,
                                bd(10), null, null, null, null, bd(20), null, null)),
                BusinessException.class);
        assertThat(hkError.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
    }

    @Test
    void crossUserAccessIsNotFound() {
        long ownerId = USER_SEQ.incrementAndGet();
        long otherId = USER_SEQ.incrementAndGet();
        StockView stock = watchlistService.create(ownerId, simpleRequest(aSecid()));

        assertThat(catchThrowableOfType(() ->
                watchlistService.update(otherId, stock.id(), simpleRequest(aSecid())), BusinessException.class)
                .errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(catchThrowableOfType(() ->
                watchlistService.history(otherId, stock.id()), BusinessException.class)
                .errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(catchThrowableOfType(() ->
                watchlistService.delete(otherId, stock.id()), BusinessException.class)
                .errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    void dormantPricesArePreservedWhenLevelsAreReduced() {
        long userId = USER_SEQ.incrementAndGet();
        StockView created = watchlistService.create(userId, request("休眠测试", "A_SHARE", aSecid(), 4, 3,
                bd(10), bd(9), bd(8), bd(7), null, bd(12), bd(13), bd(14)));

        StockView updated = watchlistService.update(userId, created.id(),
                request("休眠测试", "A_SHARE", created.secid(), 2, 3,
                        bd("9.5"), bd("8.5"), null, null, null, bd(12), bd(13), bd(14)));

        assertThat(updated.buyLevelsCount()).isEqualTo(2);
        assertThat(updated.buyPrice3()).isEqualByComparingTo("8");
        assertThat(updated.buyPrice4()).isEqualByComparingTo("7");
        assertThat(updated.buyPrice1()).isEqualByComparingTo("9.5");
    }

    @Test
    void buyPricesMustBeStrictlyDecreasing() {
        long userId = USER_SEQ.incrementAndGet();
        StockView created = watchlistService.create(userId, simpleRequest(aSecid()));

        BusinessException error = catchThrowableOfType(() -> watchlistService.update(userId, created.id(),
                        request("非法单调", "A_SHARE", created.secid(), 2, 1,
                                bd(10), bd(11), null, null, null, bd(20), null, null)),
                BusinessException.class);
        assertThat(error.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
        assertThat(error.getMessage()).contains("买1价必须高于买2价");
        assertThat(error.getMessage()).doesNotContain("buy_1");
    }

    @Test
    void historySnapshotCanBeRestored() {
        long userId = USER_SEQ.incrementAndGet();
        StockView created = watchlistService.create(userId, request("还原测试", "A_SHARE", aSecid(), 3, 2,
                bd(10), bd(9), bd(8), null, null, bd(12), bd(13), null));

        watchlistService.update(userId, created.id(), request("还原测试", "A_SHARE", created.secid(), 3, 2,
                bd(11), bd(10), bd(9), null, null, bd(13), bd(14), null));

        List<PriceHistoryView> history = watchlistService.history(userId, created.id());
        assertThat(history).hasSize(2);
        Long creationHistoryId = history.get(history.size() - 1).id();

        StockView restored = watchlistService.restore(userId, created.id(), creationHistoryId);

        assertThat(restored.buyPrice1()).isEqualByComparingTo("10");
        assertThat(restored.buyPrice2()).isEqualByComparingTo("9");
        assertThat(restored.buyPrice3()).isEqualByComparingTo("8");
        assertThat(restored.sellPrice1()).isEqualByComparingTo("12");

        List<PriceHistoryView> after = watchlistService.history(userId, created.id());
        assertThat(after).hasSize(3);
        assertThat(after.get(0).changeSource()).isEqualTo("RESTORE");
    }

    @Test
    void allocationRatiosMatchFixedPlan() {
        assertThat(AllocationPlanCalculator.ratios(2)).containsExactly(35, 65);
        assertThat(AllocationPlanCalculator.ratios(3)).containsExactly(20, 30, 50);
        assertThat(AllocationPlanCalculator.ratios(4)).containsExactly(15, 20, 25, 40);
        assertThat(AllocationPlanCalculator.ratios(5)).containsExactly(10, 15, 20, 25, 30);
        assertThat(AllocationPlanCalculator.allocate(bd(1000), 4))
                .containsExactly(bd("150.00"), bd("200.00"), bd("250.00"), bd("400.00"));
    }

    private StockUpsertRequest simpleRequest(String secid) {
        return request("简单标的", "A_SHARE", secid, 2, 2,
                bd(10), bd(9), null, null, null, bd(12), bd(13), null);
    }

    private StockUpsertRequest request(String name, String market, String secid, int buyCount, int sellCount,
                                       BigDecimal b1, BigDecimal b2, BigDecimal b3, BigDecimal b4, BigDecimal b5,
                                       BigDecimal s1, BigDecimal s2, BigDecimal s3) {
        return new StockUpsertRequest(name, market, secid, null, buyCount, sellCount,
                b1, b2, b3, b4, b5, s1, s2, s3, null, null);
    }

    private BigDecimal bd(int value) {
        return BigDecimal.valueOf(value);
    }

    private BigDecimal bd(String value) {
        return new BigDecimal(value);
    }

    @Test
    void allowsCreatingWithoutBuyOrSellPrices() {
        long userId = USER_SEQ.incrementAndGet();
        StockView created = watchlistService.create(userId, new StockUpsertRequest(
                "比亚迪", "A_SHARE", aSecid(), null, 4, 3,
                null, null, null, null, null,
                null, null, null, null, null));

        assertThat(created.buyPrice1()).isNull();
        assertThat(created.sellPrice1()).isNull();
        assertThat(watchlistService.list(userId)).hasSize(1);
    }

    @Test
    void allowsContiguousPartialPricesAndRejectsGaps() {
        long userId = USER_SEQ.incrementAndGet();
        StockView partial = watchlistService.create(userId, new StockUpsertRequest(
                "招商银行", "A_SHARE", aSecid(), null, 4, 3,
                bd("100"), bd("95"), null, null, null,
                null, null, null, null, null));
        assertThat(partial.buyPrice1()).isEqualByComparingTo("100");
        assertThat(partial.buyPrice2()).isEqualByComparingTo("95");
        assertThat(partial.sellPrice1()).isNull();

        BusinessException gapError = catchThrowableOfType(() -> watchlistService.create(userId,
                new StockUpsertRequest(
                        "中国平安", "A_SHARE", aSecid(), null, 4, 3,
                        null, bd("95"), null, null, null,
                        null, null, null, null, null)),
                BusinessException.class);
        assertThat(gapError.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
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
