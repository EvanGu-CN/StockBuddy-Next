package com.stockbuddy.core.alert.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.alert.domain.AlertView;
import com.stockbuddy.core.domain.entity.Alert;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.entity.StockAlertState;
import com.stockbuddy.core.domain.entity.UserAlertSettings;
import com.stockbuddy.core.domain.mapper.AlertMapper;
import com.stockbuddy.core.domain.mapper.StockAlertStateMapper;
import com.stockbuddy.core.domain.mapper.StockMapper;
import com.stockbuddy.core.domain.mapper.UserAlertSettingsMapper;
import com.stockbuddy.core.quote.config.QuoteProperties;
import com.stockbuddy.core.quote.domain.QuoteBatch;
import com.stockbuddy.core.quote.domain.QuoteSnapshot;
import com.stockbuddy.core.quote.domain.QuoteTarget;
import com.stockbuddy.core.quote.service.QuoteService;
import com.stockbuddy.core.service.SseProgressBroker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Price-tier alert scanner (I-01).
 *
 * <p>State machine per (user, stock, side):
 * <ol>
 *   <li>{@code tier} = deepest enabled tier whose bound is crossed by the current price;</li>
 *   <li>an alert fires only when {@code tier > visitTier} <b>and</b> {@code tier > dayCap};</li>
 *   <li>{@code visitTier} is reset to 0 as soon as the price leaves that side's zone, so a
 *       later crossing re-arms the side;</li>
 *   <li>{@code dayCap} is the deepest tier already notified today — one alert per tier per
 *       natural day;</li>
 *   <li>the first state row only seeds the current zone and never replays history;</li>
 *   <li>changing a ladder deletes the state row (see {@code WatchlistService}), so the next
 *       scan reseeds instead of replaying old crossings.</li>
 * </ol>
 *
 * <p>The whole scan is guarded by the Redis lock {@code sb2:lock:alert-scan}; quotes older
 * than five minutes are skipped rather than alerted on stale data.
 */
@Service
public class AlertScanService {

    private static final Logger log = LoggerFactory.getLogger(AlertScanService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String LOCK_KEY = "sb2:lock:alert-scan";
    private static final Duration MAX_QUOTE_AGE = Duration.ofMinutes(5);
    private static final String SSE_PREFIX = "alerts:";
    private static final DefaultRedisScript<Long> UNLOCK = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then"
                    + " return redis.call('del', KEYS[1]) else return 0 end", Long.class);

    private final StockMapper stockMapper;
    private final StockAlertStateMapper stateMapper;
    private final UserAlertSettingsMapper settingsMapper;
    private final AlertMapper alertMapper;
    private final AlertService alertService;
    private final QuoteService quoteService;
    private final QuoteProperties quoteProperties;
    private final SseProgressBroker sseProgressBroker;
    private final StringRedisTemplate redisTemplate;

    @Value("${stockbuddy.alerts.enabled:true}")
    private boolean enabled;

    @Value("${stockbuddy.alerts.lock-seconds:55}")
    private long lockSeconds;

    private Clock clock = Clock.system(ZONE);

    public AlertScanService(StockMapper stockMapper, StockAlertStateMapper stateMapper,
                            UserAlertSettingsMapper settingsMapper, AlertMapper alertMapper,
                            AlertService alertService, QuoteService quoteService,
                            QuoteProperties quoteProperties, SseProgressBroker sseProgressBroker,
                            StringRedisTemplate redisTemplate) {
        this.stockMapper = stockMapper;
        this.stateMapper = stateMapper;
        this.settingsMapper = settingsMapper;
        this.alertMapper = alertMapper;
        this.alertService = alertService;
        this.quoteService = quoteService;
        this.quoteProperties = quoteProperties;
        this.sseProgressBroker = sseProgressBroker;
        this.redisTemplate = redisTemplate;
    }

    /** Test seam: lets the golden state-machine tests advance the calendar day. */
    public void useClock(Clock clock) {
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${stockbuddy.alerts.scan-interval-ms:60000}",
            initialDelayString = "${stockbuddy.alerts.scan-initial-delay-ms:30000}")
    public void scheduledScan() {
        if (!enabled) {
            return;
        }
        try {
            int created = scanOnce();
            if (created > 0) {
                log.info("alert scan created {} alerts", created);
            }
        } catch (RuntimeException ex) {
            log.warn("alert scan failed: {}", ex.toString());
        }
    }

    /**
     * One scan pass. Returns the number of newly created alerts. The Redis lock makes the
     * pass exclusive across core-api instances; a lock loss simply skips this round.
     */
    public int scanOnce() {
        String token = UUID.randomUUID().toString();
        Boolean acquired = redisTemplate.opsForValue()
                .setIfAbsent(LOCK_KEY, token, Duration.ofSeconds(Math.max(5, lockSeconds)));
        if (!Boolean.TRUE.equals(acquired)) {
            return 0;
        }
        try {
            return doScan();
        } finally {
            releaseLock(token);
        }
    }

    private int doScan() {
        List<Stock> stocks = stockMapper.selectList(new LambdaQueryWrapper<Stock>()
                .orderByAsc(Stock::getUserId)
                .orderByAsc(Stock::getId));
        if (stocks.isEmpty()) {
            return 0;
        }

        Map<Long, UserAlertSettings> settingsByUser = settingsOf(stocks);
        Map<String, QuoteSnapshot> quotes = quotesOf(stocks);
        LocalDate today = LocalDate.now(clock);

        int created = 0;
        for (Stock stock : stocks) {
            UserAlertSettings settings = settingsByUser.get(stock.getUserId());
            if (!priceEnabled(settings)) {
                continue;
            }
            if (alertService.mutedIds(settings).contains(stock.getId())) {
                continue;
            }
            QuoteSnapshot quote = quotes.get(stock.getMarket() + ":" + stock.getSecid());
            if (quote == null || !quote.priced() || quote.stale()) {
                continue;
            }
            if (!fresh(quote.asOf())) {
                continue;
            }
            try {
                created += process(stock, quote, settings, today);
            } catch (RuntimeException ex) {
                log.warn("alert scan skipped stock {}: {}", stock.getId(), ex.toString());
            }
        }
        return created;
    }

    private Map<Long, UserAlertSettings> settingsOf(List<Stock> stocks) {
        Set<Long> userIds = new HashSet<>();
        for (Stock stock : stocks) {
            userIds.add(stock.getUserId());
        }
        Map<Long, UserAlertSettings> result = new HashMap<>();
        if (userIds.isEmpty()) {
            return result;
        }
        for (UserAlertSettings row : settingsMapper.selectList(
                new LambdaQueryWrapper<UserAlertSettings>().in(UserAlertSettings::getUserId, userIds))) {
            result.put(row.getUserId(), row);
        }
        return result;
    }

    private Map<String, QuoteSnapshot> quotesOf(List<Stock> stocks) {
        Map<String, QuoteSnapshot> result = new HashMap<>();
        int chunkSize = Math.max(1, quoteProperties.getMaxTargets());
        for (int start = 0; start < stocks.size(); start += chunkSize) {
            List<Stock> chunk = stocks.subList(start, Math.min(stocks.size(), start + chunkSize));
            List<QuoteTarget> targets = chunk.stream()
                    .map(stock -> QuoteTarget.of(stock.getMarket(), stock.getSecid()))
                    .distinct()
                    .toList();
            QuoteBatch batch = quoteService.quotes(targets);
            for (QuoteSnapshot snapshot : batch.items()) {
                if (snapshot.market() != null && snapshot.secid() != null) {
                    result.put(snapshot.market() + ":" + snapshot.secid(), snapshot);
                }
            }
        }
        return result;
    }

    private int process(Stock stock, QuoteSnapshot quote, UserAlertSettings settings, LocalDate today) {
        Ladder ladder = Ladder.of(stock);
        if (ladder == null) {
            return 0;
        }
        BigDecimal price = new BigDecimal(quote.last());
        if (price.signum() <= 0) {
            return 0;
        }
        int buyTier = ladder.buyTier(price);
        int sellTier = ladder.sellTier(price);

        StockAlertState state = stateMapper.selectOne(stock.getUserId(), stock.getId());
        if (state == null) {
            seed(stock, ladder, price, buyTier, sellTier, settings, today);
            return 0;
        }

        int created = 0;
        created += evaluateSide(stock, ladder, price, state, true, buyTier, today);
        created += evaluateSide(stock, ladder, price, state, false, sellTier, today);
        if (settings == null || settings.getNearTriggerEnabled() == null
                || settings.getNearTriggerEnabled() == 1) {
            created += evaluateNear(stock, ladder, price, state, buyTier, sellTier, settings, today);
        }

        state.setLastPrice(price);
        stateMapper.updateState(state);
        return created;
    }

    /**
     * Seeds a brand-new state row: the current zone is recorded without sending anything, so
     * enabling alerts on a stock already deep in the buy zone never replays history.
     */
    private void seed(Stock stock, Ladder ladder, BigDecimal price, int buyTier, int sellTier,
                      UserAlertSettings settings, LocalDate today) {
        StockAlertState state = new StockAlertState();
        state.setUserId(stock.getUserId());
        state.setStockId(stock.getId());
        state.setBuyTier(buyTier);
        state.setSellTier(sellTier);
        state.setBuyNotifiedTier(0);
        state.setSellNotifiedTier(0);
        state.setLastPrice(price);
        if (nearEnabled(settings) && buyTier == 0 && sellTier == 0) {
            if (ladder.nearBuy(price, pct(settings))) {
                state.setNearBuyNotifiedDate(today);
            }
            if (ladder.nearSell(price, pct(settings))) {
                state.setNearSellNotifiedDate(today);
            }
        }
        stateMapper.insertState(state);
    }

    private int evaluateSide(Stock stock, Ladder ladder, BigDecimal price, StockAlertState state,
                             boolean buySide, int tier, LocalDate today) {
        if (buySide) {
            int visit = nz(state.getBuyTier());
            if (tier == 0) {
                state.setBuyTier(0);
                return 0;
            }
            int dayCap = today.equals(state.getBuyNotifiedDate()) ? nz(state.getBuyNotifiedTier()) : 0;
            if (tier <= visit || tier <= dayCap) {
                return 0;
            }
            boolean inserted = createPriceAlert(stock, ladder, price, true, tier, today);
            // even a duplicate insert means this tier is already covered: advance the state
            state.setBuyTier(tier);
            state.setBuyNotifiedTier(tier);
            state.setBuyNotifiedDate(today);
            return inserted ? 1 : 0;
        }
        int visit = nz(state.getSellTier());
        if (tier == 0) {
            state.setSellTier(0);
            return 0;
        }
        int dayCap = today.equals(state.getSellNotifiedDate()) ? nz(state.getSellNotifiedTier()) : 0;
        if (tier <= visit || tier <= dayCap) {
            return 0;
        }
        boolean inserted = createPriceAlert(stock, ladder, price, false, tier, today);
        state.setSellTier(tier);
        state.setSellNotifiedTier(tier);
        state.setSellNotifiedDate(today);
        return inserted ? 1 : 0;
    }

    private int evaluateNear(Stock stock, Ladder ladder, BigDecimal price, StockAlertState state,
                             int buyTier, int sellTier, UserAlertSettings settings, LocalDate today) {
        if (buyTier != 0 || sellTier != 0) {
            return 0;
        }
        BigDecimal pct = pct(settings);
        int created = 0;
        if (ladder.nearBuy(price, pct) && !today.equals(state.getNearBuyNotifiedDate())) {
            if (createNearAlert(stock, ladder.buyPrice(1), price, true, today)) {
                created++;
            }
            state.setNearBuyNotifiedDate(today);
        }
        if (ladder.nearSell(price, pct) && !today.equals(state.getNearSellNotifiedDate())) {
            if (createNearAlert(stock, ladder.sellPrice(1), price, false, today)) {
                created++;
            }
            state.setNearSellNotifiedDate(today);
        }
        return created;
    }

    private boolean createPriceAlert(Stock stock, Ladder ladder, BigDecimal price, boolean buySide,
                                     int tier, LocalDate today) {
        BigDecimal bound = buySide ? ladder.buyPrice(tier) : ladder.sellPrice(tier);
        Alert alert = baseAlert(stock, "PRICE",
                tier >= 3 ? "CRITICAL" : "WARNING",
                "price:" + stock.getId() + ":" + (buySide ? "buy" : "sell") + ":" + tier + ":" + today,
                stock.getName() + " " + (buySide ? "买" : "卖") + tier + "档已触发",
                "现价 " + plain(price) + (buySide ? " ≤ 买" : " ≥ 卖") + tier + " " + plain(bound)
                        + "（" + marketLabel(stock.getMarket()) + "）",
                bound, price);
        return insert(alert);
    }

    private boolean createNearAlert(Stock stock, BigDecimal boundary, BigDecimal price,
                                    boolean buySide, LocalDate today) {
        BigDecimal distancePct = boundary.subtract(price).abs()
                .divide(boundary, 6, RoundingMode.HALF_UP)
                .multiply(new BigDecimal("100"))
                .setScale(2, RoundingMode.HALF_UP);
        Alert alert = baseAlert(stock, "NEAR_PRICE", "INFO",
                "near:" + stock.getId() + ":" + (buySide ? "buy" : "sell") + ":" + today,
                stock.getName() + " 接近" + (buySide ? "买1" : "卖1") + "档",
                "现价 " + plain(price) + " 距" + (buySide ? "买1 " : "卖1 ") + plain(boundary)
                        + " 仅 " + plain(distancePct) + "%",
                boundary, price);
        return insert(alert);
    }

    private Alert baseAlert(Stock stock, String category, String severity, String eventKey,
                            String title, String summary, BigDecimal triggerValue,
                            BigDecimal currentValue) {
        Alert alert = new Alert();
        alert.setUserId(stock.getUserId());
        alert.setStockId(stock.getId());
        alert.setStockName(stock.getName());
        alert.setMarket(stock.getMarket());
        alert.setSecid(stock.getSecid());
        alert.setCategory(category);
        alert.setSeverity(severity);
        alert.setEventKey(eventKey);
        alert.setTitle(title);
        alert.setSummary(summary);
        alert.setTargetUrl("/?stockId=" + stock.getId());
        alert.setTriggerValue(triggerValue);
        alert.setCurrentValue(currentValue);
        alert.setIsDemo(false);
        alert.setCreatedAt(LocalDateTime.now(clock));
        return alert;
    }

    private boolean insert(Alert alert) {
        try {
            alertMapper.insert(alert);
            sseProgressBroker.publish(SSE_PREFIX + alert.getUserId(), "alert", AlertView.from(alert));
            return true;
        } catch (DuplicateKeyException ex) {
            // uk_alert_user_event is the final idempotency guard (e.g. two scans racing)
            return false;
        }
    }

    private boolean fresh(String asOf) {
        if (asOf == null || asOf.isBlank()) {
            return false;
        }
        try {
            OffsetDateTime timestamp = OffsetDateTime.parse(asOf);
            Duration age = Duration.between(timestamp.toInstant(), clock.instant()).abs();
            return age.compareTo(MAX_QUOTE_AGE) <= 0;
        } catch (DateTimeParseException ex) {
            return false;
        }
    }

    private void releaseLock(String token) {
        try {
            redisTemplate.execute(UNLOCK, List.of(LOCK_KEY), token);
        } catch (RuntimeException ex) {
            log.warn("alert scan lock release failed: {}", ex.toString());
        }
    }

    private boolean priceEnabled(UserAlertSettings settings) {
        return settings == null || settings.getPriceEnabled() == null || settings.getPriceEnabled() == 1;
    }

    private boolean nearEnabled(UserAlertSettings settings) {
        return settings == null || settings.getNearTriggerEnabled() == null
                || settings.getNearTriggerEnabled() == 1;
    }

    private BigDecimal pct(UserAlertSettings settings) {
        if (settings == null || settings.getNearTriggerPct() == null) {
            return new BigDecimal("1.00");
        }
        return settings.getNearTriggerPct();
    }

    private int nz(Integer value) {
        return value == null ? 0 : value;
    }

    private String plain(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }

    private String marketLabel(String market) {
        return "HK_STOCK".equals(market) ? "港股 HKD" : "A股 CNY";
    }

    /**
     * Immutable view of the enabled ladder of one stock. Returns {@code null} when the
     * enabled levels are incomplete or violate strict ordering — such a ladder is not
     * alerted on rather than guessed.
     */
    record Ladder(int buyCount, List<BigDecimal> buys, int sellCount, List<BigDecimal> sells) {

        static Ladder of(Stock stock) {
            int buyCount = stock.getBuyLevelsCount() == null ? 0 : stock.getBuyLevelsCount();
            int sellCount = stock.getSellLevelsCount() == null ? 0 : stock.getSellLevelsCount();
            if (buyCount < 1 || buyCount > 5 || sellCount < 1 || sellCount > 5) {
                return null;
            }
            // Arrays.asList (not List.of) because dormant levels are legitimately null
            List<BigDecimal> buys = java.util.Arrays.asList(
                    stock.getBuyPrice1(), stock.getBuyPrice2(), stock.getBuyPrice3(),
                    stock.getBuyPrice4(), stock.getBuyPrice5());
            List<BigDecimal> sells = java.util.Arrays.asList(
                    stock.getSellPrice1(), stock.getSellPrice2(), stock.getSellPrice3(),
                    stock.getSellPrice4(), stock.getSellPrice5());
            for (int i = 0; i < buyCount; i++) {
                if (buys.get(i) == null || buys.get(i).signum() <= 0) {
                    return null;
                }
                if (i > 0 && buys.get(i - 1).compareTo(buys.get(i)) <= 0) {
                    return null;
                }
            }
            for (int i = 0; i < sellCount; i++) {
                if (sells.get(i) == null || sells.get(i).signum() <= 0) {
                    return null;
                }
                if (i > 0 && sells.get(i - 1).compareTo(sells.get(i)) >= 0) {
                    return null;
                }
            }
            if (buys.get(0).compareTo(sells.get(0)) >= 0) {
                return null;
            }
            return new Ladder(buyCount, buys, sellCount, sells);
        }

        BigDecimal buyPrice(int tier) {
            return buys.get(tier - 1);
        }

        BigDecimal sellPrice(int tier) {
            return sells.get(tier - 1);
        }

        int buyTier(BigDecimal price) {
            int tier = 0;
            for (int i = 1; i <= buyCount; i++) {
                if (price.compareTo(buys.get(i - 1)) <= 0) {
                    tier = i;
                }
            }
            return tier;
        }

        int sellTier(BigDecimal price) {
            int tier = 0;
            for (int i = 1; i <= sellCount; i++) {
                if (price.compareTo(sells.get(i - 1)) >= 0) {
                    tier = i;
                }
            }
            return tier;
        }

        /** {@code buy1 < price <= buy1 * (1 + pct%)}. */
        boolean nearBuy(BigDecimal price, BigDecimal pct) {
            BigDecimal buy1 = buys.get(0);
            BigDecimal upper = buy1.multiply(BigDecimal.ONE.add(
                    pct.divide(new BigDecimal("100"), 6, RoundingMode.HALF_UP)));
            return price.compareTo(buy1) > 0 && price.compareTo(upper) <= 0;
        }

        /** {@code sell1 * (1 - pct%) <= price < sell1}. */
        boolean nearSell(BigDecimal price, BigDecimal pct) {
            BigDecimal sell1 = sells.get(0);
            BigDecimal lower = sell1.multiply(BigDecimal.ONE.subtract(
                    pct.divide(new BigDecimal("100"), 6, RoundingMode.HALF_UP)));
            return price.compareTo(lower) >= 0 && price.compareTo(sell1) < 0;
        }
    }
}
