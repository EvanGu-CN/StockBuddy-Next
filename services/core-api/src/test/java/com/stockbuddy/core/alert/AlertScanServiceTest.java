package com.stockbuddy.core.alert;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.alert.service.AlertScanService;
import com.stockbuddy.core.controller.dto.StockUpsertRequest;
import com.stockbuddy.core.domain.entity.Alert;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.entity.StockAlertState;
import com.stockbuddy.core.domain.entity.User;
import com.stockbuddy.core.domain.entity.UserAlertSettings;
import com.stockbuddy.core.domain.mapper.AlertMapper;
import com.stockbuddy.core.domain.mapper.StockAlertStateMapper;
import com.stockbuddy.core.domain.mapper.StockMapper;
import com.stockbuddy.core.domain.mapper.UserAlertSettingsMapper;
import com.stockbuddy.core.domain.mapper.UserMapper;
import com.stockbuddy.core.quote.domain.QuoteBatch;
import com.stockbuddy.core.quote.domain.QuoteSnapshot;
import com.stockbuddy.core.quote.service.QuoteService;
import com.stockbuddy.core.service.WatchlistService;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * Golden state-machine tests for the I-01 price alert scanner: visitTier vs dayCap,
 * re-arming after leaving a zone, ladder changes, near-price alerts, muted symbols and
 * stale quotes.
 */
@SpringBootTest
@ActiveProfiles("test")
class AlertScanServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Autowired
    private AlertScanService scanService;

    @Autowired
    private StockMapper stockMapper;

    @Autowired
    private StockAlertStateMapper stateMapper;

    @Autowired
    private AlertMapper alertMapper;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private UserAlertSettingsMapper settingsMapper;

    @Autowired
    private WatchlistService watchlistService;

    @MockBean
    private QuoteService quoteService;

    private MutableClock clock;
    private Long userId;
    private Long stockId;
    private String secid;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-12-04T02:00:00Z"), ZONE);
        scanService.useClock(clock);
        userId = seedUser();
        // unique secid per test method: the shared H2 DB keeps rows from earlier tests,
        // and a shared quote stub would otherwise alert on all of them
        secid = "1." + (100000 + Math.floorMod(UUID.randomUUID().hashCode(), 900000));
        stockId = seedStock(userId, new BigDecimal("50"), new BigDecimal("45"),
                new BigDecimal("70"), new BigDecimal("75"));
        reset(quoteService);
    }

    @Test
    void firstScanSeedsTheZoneAndNeverReplaysHistory() {
        stubPrice("55.00");
        assertThat(scanService.scanOnce()).isZero();
        StockAlertState seeded = stateMapper.selectOne(userId, stockId);
        assertThat(seeded).isNotNull();
        assertThat(seeded.getBuyTier()).isZero();
        assertThat(seeded.getSellTier()).isZero();

        stubPrice("49.00");
        assertThat(scanService.scanOnce()).isEqualTo(1);
        assertThat(alerts()).hasSize(1);
        assertThat(alerts().get(0).getTitle()).contains("买1档已触发");

        // same tier, same day: never duplicated
        assertThat(scanService.scanOnce()).isZero();
        assertThat(alerts()).hasSize(1);

        stubPrice("44.00");
        assertThat(scanService.scanOnce()).isEqualTo(1);
        assertThat(alerts()).hasSize(2);
        assertThat(alerts().stream().map(Alert::getTitle).toList())
                .anyMatch(title -> title.contains("买2档已触发"));
    }

    @Test
    void leavingTheZoneRearmsButTheSameDayCapStillBlocksADuplicate() {
        stubPrice("55.00");
        scanService.scanOnce();
        stubPrice("49.00");
        assertThat(scanService.scanOnce()).isEqualTo(1);

        // back above buy1: the buy side is re-armed (visitTier = 0)
        stubPrice("60.00");
        assertThat(scanService.scanOnce()).isZero();
        assertThat(stateMapper.selectOne(userId, stockId).getBuyTier()).isZero();

        // re-entering buy1 on the same day is blocked by dayCap
        stubPrice("49.00");
        assertThat(scanService.scanOnce()).isZero();
        assertThat(alerts()).hasSize(1);

        // next natural day the same crossing is allowed again (new event key);
        // re-stub so the quote timestamp follows the advanced clock
        clock.advance(Duration.ofDays(1));
        stubPrice("49.00");
        assertThat(scanService.scanOnce()).isEqualTo(1);
        assertThat(alerts()).hasSize(2);
    }

    @Test
    void changingTheLadderDeletesTheStateAndReseedsWithoutReplay() {
        stubPrice("55.00");
        scanService.scanOnce(); // seed a waiting state first
        stubPrice("44.00");
        scanService.scanOnce();
        assertThat(alerts()).hasSize(1);
        assertThat(stateMapper.selectOne(userId, stockId).getBuyTier()).isEqualTo(2);

        watchlistService.update(userId, stockId, new StockUpsertRequest(
                "中国平安", "A_SHARE", secid, null, 2, 2,
                new BigDecimal("40"), new BigDecimal("35"), null, null, null,
                new BigDecimal("70"), new BigDecimal("75"), null, null, null));

        assertThat(stateMapper.selectOne(userId, stockId)).isNull();

        // 44 is above the new buy1 (40): the reseed records "waiting" without an alert
        assertThat(scanService.scanOnce()).isZero();
        assertThat(alerts()).hasSize(1);
        StockAlertState reseeded = stateMapper.selectOne(userId, stockId);
        assertThat(reseeded.getBuyTier()).isZero();
    }

    @Test
    void mutedStockIsSkippedEntirely() {
        UserAlertSettings settings = new UserAlertSettings();
        settings.setUserId(userId);
        settings.setPriceEnabled(1);
        settings.setNearTriggerEnabled(1);
        settings.setNearTriggerPct(new BigDecimal("1.00"));
        settings.setMutedStockIds("[" + stockId + "]");
        settingsMapper.insert(settings);

        stubPrice("44.00");
        assertThat(scanService.scanOnce()).isZero();
        assertThat(alerts()).isEmpty();
        assertThat(stateMapper.selectOne(userId, stockId)).isNull();
    }

    @Test
    void staleQuotesAreNeverAlertedOn() {
        stubPrice("44.00", clock.instant().minus(Duration.ofMinutes(10)), false);
        assertThat(scanService.scanOnce()).isZero();
        assertThat(alerts()).isEmpty();

        stubPrice("44.00", clock.instant(), true);
        assertThat(scanService.scanOnce()).isZero();
        assertThat(alerts()).isEmpty();
    }

    @Test
    void nearPriceAlertFiresAtMostOncePerDay() {
        stubPrice("55.00");
        scanService.scanOnce(); // seed a waiting state on day 0

        clock.advance(Duration.ofDays(1));
        stubPrice("50.40"); // buy1=50, default 1% => upper bound 50.50
        assertThat(scanService.scanOnce()).isEqualTo(1);
        Alert alert = alerts().get(0);
        assertThat(alert.getCategory()).isEqualTo("NEAR_PRICE");
        assertThat(alert.getTitle()).contains("接近买1档");
        assertThat(alert.getEventKey()).contains("near:" + stockId + ":buy:");

        // same natural day: never a second NEAR_PRICE
        assertThat(scanService.scanOnce()).isZero();
        assertThat(alerts()).hasSize(1);

        // next day the near band re-arms (fresh quote timestamp for the new day)
        clock.advance(Duration.ofDays(1));
        stubPrice("50.40");
        assertThat(scanService.scanOnce()).isEqualTo(1);
        assertThat(alerts()).hasSize(2);
    }

    @Test
    void seedingInsideTheNearBandDoesNotReplayAnAlert() {
        stubPrice("50.40");
        assertThat(scanService.scanOnce()).isZero();
        assertThat(alerts()).isEmpty();
        assertThat(stateMapper.selectOne(userId, stockId).getNearBuyNotifiedDate())
                .isEqualTo(LocalDate.now(clock));
    }

    // ------------------------------------------------------------------ helpers

    private List<Alert> alerts() {
        return alertMapper.selectList(new LambdaQueryWrapper<Alert>()
                .eq(Alert::getUserId, userId)
                .orderByAsc(Alert::getId));
    }

    private void stubPrice(String price) {
        stubPrice(price, clock.instant(), false);
    }

    private void stubPrice(String price, Instant at, boolean stale) {
        String asOf = OffsetDateTime.ofInstant(at, ZONE).toString();
        reset(quoteService);
        when(quoteService.quotes(any())).thenReturn(new QuoteBatch(
                List.of(new QuoteSnapshot("A_SHARE", secid, "CNY", "中国平安", price,
                        null, null, null, null, null, null, null, null, null, null, null,
                        null, "TENCENT", asOf, stale, null)),
                "OK", asOf));
    }

    private Long seedUser() {
        User user = new User();
        user.setUsername("alert_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10));
        user.setPasswordHash("x");
        user.setRole("USER");
        user.setVipLevel(0);
        userMapper.insert(user);
        return user.getId();
    }

    private Long seedStock(Long ownerId, BigDecimal buy1, BigDecimal buy2,
                           BigDecimal sell1, BigDecimal sell2) {
        Stock stock = new Stock();
        stock.setUserId(ownerId);
        stock.setName("中国平安");
        stock.setMarket("A_SHARE");
        stock.setSecid(secid);
        stock.setCurrency("CNY");
        stock.setBuyLevelsCount(2);
        stock.setSellLevelsCount(2);
        stock.setBuyPrice1(buy1);
        stock.setBuyPrice2(buy2);
        stock.setSellPrice1(sell1);
        stock.setSellPrice2(sell2);
        stock.setDeleted(0);
        stock.setActiveFlag(1);
        stockMapper.insert(stock);
        return stock.getId();
    }

    /** Manually advanced clock so the day-cap tests are deterministic. */
    private static final class MutableClock extends Clock {

        private Instant instant;
        private final ZoneId zone;

        private MutableClock(Instant instant, ZoneId zone) {
            this.instant = instant;
            this.zone = zone;
        }

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId newZone) {
            return new MutableClock(instant, newZone);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
