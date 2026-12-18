package com.stockbuddy.core.quote.service;

import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.quote.config.QuoteProperties;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * Trading-session awareness for cache TTL selection.
 *
 * <p>A-share sessions: 09:30–11:30 / 13:00–15:00. HK sessions: 09:30–12:00 / 13:00–16:00.
 * Public holidays are intentionally not modelled: outside a real session the only
 * consequence is a shorter (10s) cache TTL, which is safe.
 */
@Component
public class MarketSession {

    private static final LocalTime A_AM_OPEN = LocalTime.of(9, 30);
    private static final LocalTime A_AM_CLOSE = LocalTime.of(11, 30);
    private static final LocalTime A_PM_OPEN = LocalTime.of(13, 0);
    private static final LocalTime A_PM_CLOSE = LocalTime.of(15, 0);

    private static final LocalTime HK_AM_CLOSE = LocalTime.of(12, 0);
    private static final LocalTime HK_PM_CLOSE = LocalTime.of(16, 0);

    private final QuoteProperties properties;
    private final ZoneId zone;

    public MarketSession(QuoteProperties properties) {
        this.properties = properties;
        this.zone = ZoneId.of(properties.getTimezone());
    }

    public ZonedDateTime now() {
        return ZonedDateTime.now(zone);
    }

    public boolean isOpen(String market, ZonedDateTime moment) {
        DayOfWeek day = moment.getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) {
            return false;
        }
        LocalTime time = moment.toLocalTime();
        if (MarketValidator.A_SHARE.equals(market)) {
            return between(time, A_AM_OPEN, A_AM_CLOSE) || between(time, A_PM_OPEN, A_PM_CLOSE);
        }
        if (MarketValidator.HK_STOCK.equals(market)) {
            return between(time, A_AM_OPEN, HK_AM_CLOSE) || between(time, A_PM_OPEN, HK_PM_CLOSE);
        }
        return false;
    }

    public Duration cacheTtl(String market) {
        return properties.cacheTtl(isOpen(market, now()));
    }

    private static boolean between(LocalTime time, LocalTime start, LocalTime end) {
        return !time.isBefore(start) && time.isBefore(end);
    }
}
