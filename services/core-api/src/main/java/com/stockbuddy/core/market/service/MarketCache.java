package com.stockbuddy.core.market.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.market.config.MarketProperties;
import com.stockbuddy.core.quote.service.MarketSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/**
 * Redis cache for public market sections.
 *
 * <ul>
 *   <li>{@code sb2:mkt:{section}} — short-lived section payload;</li>
 *   <li>{@code sb2:mkt:last:{section}} — last known good payload, served with
 *       {@code stale=true} when the upstream is unavailable.</li>
 * </ul>
 *
 * <p>Only public objective market data is cached here; no user-private data ever enters these
 * keys. A broken Redis degrades to a cache miss.
 */
@Component
public class MarketCache {

    private static final Logger log = LoggerFactory.getLogger(MarketCache.class);
    private static final String SECTION_PREFIX = "sb2:mkt:";
    private static final String LAST_GOOD_PREFIX = "sb2:mkt:last:";
    private static final String NOTE_PREFIX = "sb2:mkt:note:";
    private static final Duration NOTE_TTL = Duration.ofHours(6);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final MarketProperties properties;
    private final MarketSession marketSession;

    public MarketCache(StringRedisTemplate redisTemplate, ObjectMapper objectMapper,
                       MarketProperties properties, MarketSession marketSession) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.marketSession = marketSession;
    }

    public boolean sessionOpen() {
        return marketSession.isOpen(MarketValidator.A_SHARE, marketSession.now());
    }

    public <T> Optional<T> get(String section, TypeReference<T> type) {
        return read(SECTION_PREFIX + section, type);
    }

    public <T> void put(String section, T value) {
        write(SECTION_PREFIX + section, value, properties.cacheTtl(sessionOpen()));
    }

    /**
     * 上游失败时的短缓存：同一故障窗口内复用降级结果，不再每个请求都等一次上游超时。
     * 缓存内容仍是真实的降级视图（status / stale / error / last-good 原样保留）。
     */
    public <T> void putDegraded(String section, T value) {
        write(SECTION_PREFIX + section, value, properties.failureTtl());
    }

    public <T> Optional<T> getLastGood(String section, TypeReference<T> type) {
        return read(LAST_GOOD_PREFIX + section, type);
    }

    public <T> void putLastGood(String section, T value) {
        write(LAST_GOOD_PREFIX + section, value, properties.lastGoodTtl());
    }

    public void evict(String section) {
        try {
            redisTemplate.delete(SECTION_PREFIX + section);
        } catch (RuntimeException ex) {
            log.debug("market cache evict failed for {}: {}", section, ex.toString());
        }
    }

    /** Key used by tests and operations to inspect the cache; not part of the API. */
    public String key(String section) {
        return SECTION_PREFIX + section;
    }

    public String lastGoodKey(String section) {
        return LAST_GOOD_PREFIX + section;
    }

    /**
     * Remembers why a metric could not be fetched, so a later read-only request can still
     * state the real reason instead of a generic "no data yet".
     */
    public void putNote(String key, String note) {
        writeString(NOTE_PREFIX + key, note, NOTE_TTL);
    }

    public Optional<String> getNote(String key) {
        try {
            return Optional.ofNullable(redisTemplate.opsForValue().get(NOTE_PREFIX + key));
        } catch (RuntimeException ex) {
            log.debug("market note read failed for {}: {}", key, ex.toString());
            return Optional.empty();
        }
    }

    public void clearNote(String key) {
        try {
            redisTemplate.delete(NOTE_PREFIX + key);
        } catch (RuntimeException ex) {
            log.debug("market note delete failed for {}: {}", key, ex.toString());
        }
    }

    private void writeString(String key, String value, Duration ttl) {
        try {
            redisTemplate.opsForValue().set(key, value, ttl);
        } catch (RuntimeException ex) {
            log.debug("market cache write failed for {}: {}", key, ex.toString());
        }
    }

    private <T> Optional<T> read(String key, TypeReference<T> type) {
        try {
            String payload = redisTemplate.opsForValue().get(key);
            if (payload == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(objectMapper.readValue(payload, type));
        } catch (Exception ex) {
            log.debug("market cache read failed for {}: {}", key, ex.toString());
            return Optional.empty();
        }
    }

    private <T> void write(String key, T value, Duration ttl) {
        try {
            redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(value), ttl);
        } catch (Exception ex) {
            log.debug("market cache write failed for {}: {}", key, ex.toString());
        }
    }
}
