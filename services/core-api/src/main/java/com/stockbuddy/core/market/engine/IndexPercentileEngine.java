package com.stockbuddy.core.market.engine;

import com.stockbuddy.core.market.domain.IndexValuationView;
import com.stockbuddy.core.market.domain.MarketSectionView;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Deterministic percentile over an index valuation series.
 *
 * <p>Mid-rank definition: with the samples sorted ascending,
 * {@code p = (count(< current) + 0.5 * count(== current)) / n * 100}, rounded HALF_UP to two
 * decimals. The engine lives in Java on purpose — the upstream series is untrusted input and
 * every published ratio must be reproducible with {@link BigDecimal}.
 *
 * <p>It never invents a value: an empty series is {@code NO_SOURCE} and a series shorter than
 * {@code minSamples} is {@code INSUFFICIENT_SAMPLES} with {@code percentile = null}.
 */
public class IndexPercentileEngine {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final int minSamples;

    public IndexPercentileEngine(int minSamples) {
        this.minSamples = Math.max(1, minSamples);
    }

    public record Result(String status,
                         BigDecimal current,
                         BigDecimal percentile,
                         Integer sampleCount,
                         String latestTradeDate) {
    }

    public Result compute(List<IndexValuationView.SeriesPoint> series, LocalDate cutoff) {
        List<IndexValuationView.SeriesPoint> samples = new ArrayList<>();
        String newestAnyDate = null;
        for (IndexValuationView.SeriesPoint point : series == null ? List.<IndexValuationView.SeriesPoint>of() : series) {
            LocalDate tradeDate = parseDate(point.tradeDate());
            if (tradeDate == null) {
                continue;
            }
            if (newestAnyDate == null || tradeDate.toString().compareTo(newestAnyDate) > 0) {
                newestAnyDate = tradeDate.toString();
            }
            if (cutoff != null && tradeDate.isBefore(cutoff)) {
                continue;
            }
            if (point.peg() != null) {
                samples.add(point);
            }
        }

        if (samples.isEmpty()) {
            return new Result(MarketSectionView.STATUS_NO_SOURCE, null, null, 0, newestAnyDate);
        }

        IndexValuationView.SeriesPoint latest = samples.stream()
                .max(Comparator.comparing(point -> parseDate(point.tradeDate())))
                .orElseThrow();
        BigDecimal current = latest.peg();
        int n = samples.size();
        if (n < minSamples) {
            return new Result(MarketSectionView.STATUS_INSUFFICIENT_SAMPLES, current, null, n,
                    latest.tradeDate());
        }

        long less = samples.stream().filter(point -> point.peg().compareTo(current) < 0).count();
        long equal = samples.stream().filter(point -> point.peg().compareTo(current) == 0).count();
        // (less + 0.5 * equal) / n * 100 without an intermediate decimal: (2*less + equal) / (2*n) * 100
        BigDecimal percentile = BigDecimal.valueOf(2 * less + equal)
                .multiply(HUNDRED)
                .divide(BigDecimal.valueOf(2L * n), 2, RoundingMode.HALF_UP);
        return new Result(MarketSectionView.STATUS_OK, current, percentile, n, latest.tradeDate());
    }

    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
