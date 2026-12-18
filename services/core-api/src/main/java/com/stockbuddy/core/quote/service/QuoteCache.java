package com.stockbuddy.core.quote.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.quote.config.QuoteProperties;
import com.stockbuddy.core.quote.domain.QuoteSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/**
 * Redis cache for public quote snapshots (Appendix B key spec).
 *
 * <ul>
 *   <li>{@code sb2:q:{market}:{secid}} — 10s while open, 600s while closed;</li>
 *   <li>{@code sb2:q:last:{market}:{secid}} — last known good snapshot, used only when the
 *       upstream chain is unavailable (served with {@code stale=true}).</li>
 * </ul>
 *
 * <p>Cache failures degrade to a cache miss: a broken Redis must never fail a quote request.
 */
@Component
public class QuoteCache {

    private static final Logger log = LoggerFactory.getLogger(QuoteCache.class);
    private static final String QUOTE_PREFIX = "sb2:q:";
    private static final String LAST_GOOD_PREFIX = "sb2:q:last:";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final QuoteProperties properties;
    private final MarketSession marketSession;

    public QuoteCache(StringRedisTemplate redisTemplate, ObjectMapper objectMapper,
                      QuoteProperties properties, MarketSession marketSession) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.marketSession = marketSession;
    }

    public Optional<QuoteSnapshot> get(String market, String secid) {
        return read(QUOTE_PREFIX + market + ":" + secid);
    }

    public void put(QuoteSnapshot snapshot) {
        write(QUOTE_PREFIX + snapshot.market() + ":" + snapshot.secid(), snapshot,
                marketSession.cacheTtl(snapshot.market()));
    }

    public Optional<QuoteSnapshot> getLastGood(String market, String secid) {
        return read(LAST_GOOD_PREFIX + market + ":" + secid);
    }

    public void putLastGood(QuoteSnapshot snapshot) {
        write(LAST_GOOD_PREFIX + snapshot.market() + ":" + snapshot.secid(), snapshot,
                properties.lastGoodTtl());
    }

    public void evict(String market, String secid) {
        try {
            redisTemplate.delete(QUOTE_PREFIX + market + ":" + secid);
        } catch (RuntimeException ex) {
            log.debug("quote cache evict failed: {}", ex.toString());
        }
    }

    /** Key used by tests and operations to inspect the cache; not part of the API. */
    public String cacheKey(String market, String secid) {
        return QUOTE_PREFIX + market + ":" + secid;
    }

    public String lastGoodKey(String market, String secid) {
        return LAST_GOOD_PREFIX + market + ":" + secid;
    }

    private Optional<QuoteSnapshot> read(String key) {
        try {
            String payload = redisTemplate.opsForValue().get(key);
            if (payload == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(objectMapper.readValue(payload, QuoteSnapshot.class));
        } catch (Exception ex) {
            log.debug("quote cache read failed for {}: {}", key, ex.toString());
            return Optional.empty();
        }
    }

    private void write(String key, QuoteSnapshot snapshot, Duration ttl) {
        try {
            redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(snapshot), ttl);
        } catch (Exception ex) {
            log.debug("quote cache write failed for {}: {}", key, ex.toString());
        }
    }
}
