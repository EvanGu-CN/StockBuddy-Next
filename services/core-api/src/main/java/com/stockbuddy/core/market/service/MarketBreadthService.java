package com.stockbuddy.core.market.service;

import com.stockbuddy.core.market.client.MarketUpstreamGateway;
import com.stockbuddy.core.market.domain.MarketBreadthView;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Validation and derivation for the breadth section.
 *
 * <p>The upstream counts are untrusted input: a negative count, or a set that does not add up
 * to the reported total, is rejected instead of being rendered. The advance / decline ratio is
 * derived here with {@link BigDecimal}; a zero decline count yields {@code null} rather than a
 * division by zero.
 */
@Service
public class MarketBreadthService {

    public static final String ERROR_INVALID_COUNTS = "breadth_invalid_counts";

    public record Validated(MarketBreadthView view, String error) {
    }

    public Validated validate(MarketUpstreamGateway.BreadthUpstream upstream) {
        if (upstream == null) {
            return new Validated(null, "breadth_unavailable");
        }
        if (anyNegative(upstream)) {
            return new Validated(null, ERROR_INVALID_COUNTS);
        }
        if (upstream.total() != null && upstream.up() != null && upstream.down() != null
                && upstream.flat() != null && upstream.unknown() != null) {
            long sum = (long) upstream.up() + upstream.down() + upstream.flat() + upstream.unknown();
            if (sum != upstream.total()) {
                return new Validated(null, ERROR_INVALID_COUNTS);
            }
        }
        return new Validated(new MarketBreadthView(
                upstream.tradeDate(),
                upstream.total(),
                upstream.up(),
                upstream.down(),
                upstream.flat(),
                upstream.unknown(),
                upstream.limitUp(),
                upstream.limitDown(),
                ratio(upstream.up(), upstream.down()),
                upstream.method(),
                note(upstream)), null);
    }

    public MarketBreadthView fromSnapshot(MarketSnapshotRepository.BreadthSnapshot snapshot) {
        return new MarketBreadthView(
                snapshot.tradeDate(),
                snapshot.total(),
                snapshot.up(),
                snapshot.down(),
                snapshot.flat(),
                snapshot.unknown(),
                snapshot.limitUp(),
                snapshot.limitDown(),
                ratio(snapshot.up(), snapshot.down()),
                snapshot.method(),
                "来自本地快照（最近一次成功抓取）");
    }

    private static boolean anyNegative(MarketUpstreamGateway.BreadthUpstream upstream) {
        return isNegative(upstream.total()) || isNegative(upstream.up()) || isNegative(upstream.down())
                || isNegative(upstream.flat()) || isNegative(upstream.unknown())
                || isNegative(upstream.limitUp()) || isNegative(upstream.limitDown());
    }

    private static boolean isNegative(Integer value) {
        return value != null && value < 0;
    }

    private static BigDecimal ratio(Integer up, Integer down) {
        if (up == null || down == null || down == 0) {
            return null;
        }
        return BigDecimal.valueOf(up).divide(BigDecimal.valueOf(down), 4, RoundingMode.HALF_UP);
    }

    private static String note(MarketUpstreamGateway.BreadthUpstream upstream) {
        if (upstream.error() == null) {
            return null;
        }
        return switch (upstream.error()) {
            case "breadth_suspended_unverified" -> "存在停牌/无涨跌幅标的，其数量无法证明，下跌家数与未知家数留空";
            case "breadth_budget_exceeded" -> "数据请求次数已达上限，仅保留已确认的家数";
            case "breadth_unsorted" -> "数据排序不符合预期，家数未采用";
            case "breadth_limit_unavailable" -> "涨跌停家数暂不可用";
            default -> "数据源返回错误：" + upstream.error();
        };
    }
}
