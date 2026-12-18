package com.stockbuddy.core.quote.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.quote.config.QuoteProperties;
import com.stockbuddy.core.quote.domain.KlineSeries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/**
 * Redis cache for <em>public</em> K-line series (Appendix B: {@code sb2:k:{market}:{secid}:{range}}, 300s).
 *
 * <p>Only {@link KlineSeries} is stored. The per-user overlay never enters this cache —
 * that is enforced by the type itself, not by convention, so two users reading the same
 * series can never observe each other's price tiers.
 *
 * <p>A broken Redis degrades to a cache miss instead of failing the request.
 */
@Component
public class KlineCache {

    private static final Logger log = LoggerFactory.getLogger(KlineCache.class);
    private static final String PREFIX = "sb2:k:";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final QuoteProperties properties;

    public KlineCache(StringRedisTemplate redisTemplate, ObjectMapper objectMapper, QuoteProperties properties) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public Optional<KlineSeries> get(String market, String secid, String range) {
        String key = cacheKey(market, secid, range);
        try {
            String payload = redisTemplate.opsForValue().get(key);
            if (payload == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(objectMapper.readValue(payload, KlineSeries.class));
        } catch (Exception ex) {
            log.debug("kline cache read failed for {}: {}", key, ex.toString());
            return Optional.empty();
        }
    }

    public void put(KlineSeries series) {
        if (series == null || !series.cacheable()) {
            return;
        }
        String key = cacheKey(series.market(), series.secid(), series.range());
        try {
            redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(series),
                    Duration.ofSeconds(properties.getKlineCacheSeconds()));
        } catch (Exception ex) {
            log.debug("kline cache write failed for {}: {}", key, ex.toString());
        }
    }

    public void evict(String market, String secid, String range) {
        try {
            redisTemplate.delete(cacheKey(market, secid, range));
        } catch (RuntimeException ex) {
            log.debug("kline cache evict failed: {}", ex.toString());
        }
    }

    public String cacheKey(String market, String secid, String range) {
        return PREFIX + market + ":" + secid + ":" + range;
    }
}
