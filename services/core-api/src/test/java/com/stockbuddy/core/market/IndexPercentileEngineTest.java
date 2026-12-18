package com.stockbuddy.core.market;

import com.stockbuddy.core.market.domain.IndexValuationView;
import com.stockbuddy.core.market.domain.MarketSectionView;
import com.stockbuddy.core.market.engine.IndexPercentileEngine;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class IndexPercentileEngineTest {

    private final IndexPercentileEngine engine = new IndexPercentileEngine(3);

    private static IndexValuationView.SeriesPoint point(String tradeDate, String peg) {
        return new IndexValuationView.SeriesPoint(tradeDate, new BigDecimal("4000.00"),
                peg == null ? null : new BigDecimal(peg));
    }

    @Test
    void midRankUsesHalfOfTheTiesAndRoundsHalfUp() {
        List<IndexValuationView.SeriesPoint> series = List.of(
                point("2026-12-01", "10"),
                point("2026-12-02", "12"),
                point("2026-12-03", "12"),
                point("2026-12-04", "20"));

        IndexPercentileEngine.Result result = engine.compute(series, LocalDate.parse("2026-01-01"));

        // current = 20 (newest), less = 3, equal = 1 -> (3 + 0.5) / 4 * 100 = 87.5
        assertThat(result.status()).isEqualTo(MarketSectionView.STATUS_OK);
        assertThat(result.current()).isEqualByComparingTo("20");
        assertThat(result.percentile()).isEqualByComparingTo("87.50");
        assertThat(result.sampleCount()).isEqualTo(4);
        assertThat(result.latestTradeDate()).isEqualTo("2026-12-04");
    }

    @Test
    void allEqualSamplesGiveFiftyPercent() {
        List<IndexValuationView.SeriesPoint> series = List.of(
                point("2026-12-01", "13.3"),
                point("2026-12-02", "13.3"),
                point("2026-12-03", "13.3"));

        IndexPercentileEngine.Result result = engine.compute(series, LocalDate.parse("2026-01-01"));

        assertThat(result.percentile()).isEqualByComparingTo("50.00");
    }

    @Test
    void tooFewSamplesPublishNoPercentile() {
        List<IndexValuationView.SeriesPoint> series = List.of(
                point("2026-12-01", "10"),
                point("2026-12-02", "11"));

        IndexPercentileEngine.Result result = engine.compute(series, LocalDate.parse("2026-01-01"));

        assertThat(result.status()).isEqualTo(MarketSectionView.STATUS_INSUFFICIENT_SAMPLES);
        assertThat(result.percentile()).isNull();
        assertThat(result.current()).isEqualByComparingTo("11");
        assertThat(result.sampleCount()).isEqualTo(2);
    }

    @Test
    void emptySeriesIsNoSourceRatherThanZero() {
        IndexPercentileEngine.Result result = engine.compute(List.of(), LocalDate.parse("2026-01-01"));

        assertThat(result.status()).isEqualTo(MarketSectionView.STATUS_NO_SOURCE);
        assertThat(result.current()).isNull();
        assertThat(result.percentile()).isNull();
        assertThat(result.sampleCount()).isZero();
    }

    @Test
    void pointsBeforeTheCutoffAreExcluded() {
        List<IndexValuationView.SeriesPoint> series = List.of(
                point("2020-12-01", "1"),
                point("2020-12-02", "2"),
                point("2026-12-01", "10"),
                point("2026-12-02", "11"),
                point("2026-12-03", "12"));

        IndexPercentileEngine.Result result = engine.compute(series, LocalDate.parse("2026-01-01"));

        assertThat(result.sampleCount()).isEqualTo(3);
        assertThat(result.percentile()).isEqualByComparingTo("83.33");
    }

    @Test
    void aMissingLatestPointFallsBackToTheNewestUsableSample() {
        List<IndexValuationView.SeriesPoint> series = new ArrayList<>();
        series.add(point("2026-12-01", "10"));
        series.add(point("2026-12-02", "11"));
        series.add(point("2026-12-03", "12"));
        series.add(point("2026-12-04", null));

        IndexPercentileEngine.Result result = engine.compute(series, LocalDate.parse("2026-01-01"));

        assertThat(result.status()).isEqualTo(MarketSectionView.STATUS_OK);
        assertThat(result.current()).isEqualByComparingTo("12");
        assertThat(result.latestTradeDate()).isEqualTo("2026-12-03");
        assertThat(result.sampleCount()).isEqualTo(3);
    }

    @Test
    void unparsableDatesAreIgnoredInsteadOfCrashing() {
        List<IndexValuationView.SeriesPoint> series = List.of(
                point("not-a-date", "10"),
                point("2026-12-01", "10"),
                point("2026-12-02", "11"),
                point("2026-12-03", "12"));

        IndexPercentileEngine.Result result = engine.compute(series, LocalDate.parse("2026-01-01"));

        assertThat(result.sampleCount()).isEqualTo(3);
        assertThat(result.status()).isEqualTo(MarketSectionView.STATUS_OK);
    }
}
