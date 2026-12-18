package com.stockbuddy.core.company.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.company.client.CompanyMarketDataGateway;
import com.stockbuddy.core.company.config.CompanyProperties;
import com.stockbuddy.core.company.domain.FxRate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;

/**
 * HKD/CNY spot rate with a one-hour cache (design doc §7.9) plus a last-known-good copy
 * for degradation.
 *
 * <p>Keys: {@code sb2:fx:HKDCNY} (1h) and {@code sb2:fx:last:HKDCNY} (7d). A Redis outage
 * degrades to a direct upstream call; an upstream outage degrades to the last good rate
 * marked {@code stale=true}.
 */
@Service
public class FxService {

    private static final Logger log = LoggerFactory.getLogger(FxService.class);
    private static final String CACHE_KEY = "sb2:fx:HKDCNY";
    private static final String LAST_GOOD_KEY = "sb2:fx:last:HKDCNY";

    private final CompanyMarketDataGateway gateway;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final CompanyProperties properties;

    public FxService(CompanyMarketDataGateway gateway, StringRedisTemplate redisTemplate,
                     ObjectMapper objectMapper, CompanyProperties properties) {
        this.gateway = gateway;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    /** Returns {@code null} only when the feed is down and no previous rate was cached. */
    public FxRate hkdCny() {
        Optional<FxRate> cached = read(CACHE_KEY, false);
        if (cached.isPresent()) {
            return cached.get();
        }
        try {
            FxRate fresh = gateway.hkdCny();
            write(CACHE_KEY, fresh, Duration.ofSeconds(properties.getFxCacheSeconds()));
            write(LAST_GOOD_KEY, fresh, Duration.ofSeconds(properties.getFxLastGoodTtlSeconds()));
            return fresh;
        } catch (RuntimeException ex) {
            log.warn("fx upstream unavailable, falling back to last known good: {}", ex.toString());
            return read(LAST_GOOD_KEY, true).orElse(null);
        }
    }

    private Optional<FxRate> read(String key, boolean stale) {
        try {
            String payload = redisTemplate.opsForValue().get(key);
            if (payload == null) {
                return Optional.empty();
            }
            FxRate rate = objectMapper.readValue(payload, FxRate.class);
            if (rate.rate() == null || rate.rate().signum() <= 0) {
                return Optional.empty();
            }
            return Optional.of(stale ? rate.asStale() : rate);
        } catch (Exception ex) {
            log.debug("fx cache read failed for {}: {}", key, ex.toString());
            return Optional.empty();
        }
    }

    private void write(String key, FxRate rate, Duration ttl) {
        try {
            redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(rate), ttl);
        } catch (Exception ex) {
            log.debug("fx cache write failed for {}: {}", key, ex.toString());
        }
    }
}
