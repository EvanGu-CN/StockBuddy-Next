package com.stockbuddy.core.market.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.governance.RedisLuaRateLimiter;
import com.stockbuddy.core.market.client.MarketUpstreamGateway;
import com.stockbuddy.core.market.config.MarketProperties;
import com.stockbuddy.core.market.domain.IndexCatalog;
import com.stockbuddy.core.market.domain.IndexQuoteView;
import com.stockbuddy.core.market.domain.IndexValuationView;
import com.stockbuddy.core.market.domain.MarketBreadthView;
import com.stockbuddy.core.market.domain.MarketCoverageView;
import com.stockbuddy.core.market.domain.MarketOverviewView;
import com.stockbuddy.core.market.domain.MarketSectionView;
import com.stockbuddy.core.market.domain.MarketSectorView;
import com.stockbuddy.core.market.engine.IndexPercentileEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;

/**
 * Market observation read model (N-02).
 *
 * <p>Every section degrades on its own: cache → persisted snapshot → upstream, and a failing
 * source never blanks the other sections. Values are never invented — a metric without a free
 * source is reported as {@code NO_SOURCE} / {@code MISSING} / {@code DOWN} and the coverage
 * section states it explicitly.
 */
@Service
public class MarketService {

    private static final Logger log = LoggerFactory.getLogger(MarketService.class);

    private static final String SOURCE_EASTMONEY = "EASTMONEY";
    private static final String SOURCE_TENCENT = "TENCENT";
    private static final String SOURCE_CSINDEX = "CSINDEX";
    private static final String SECTION_INDICES = "indices";
    private static final String SECTION_BREADTH = "breadth";
    private static final String SECTION_SECTORS = "sectors";
    private static final String REFRESH_KEY_PREFIX = "sb2:mkt:refresh:";
    private static final LocalTime A_SHARE_CLOSE = LocalTime.of(15, 0);

    private static final TypeReference<MarketSectionView<List<IndexQuoteView>>> INDICES_TYPE =
            new TypeReference<>() {
            };
    private static final TypeReference<MarketSectionView<MarketBreadthView>> BREADTH_TYPE =
            new TypeReference<>() {
            };
    private static final TypeReference<MarketSectionView<MarketSectorView>> SECTORS_TYPE =
            new TypeReference<>() {
            };

    private final MarketUpstreamGateway gateway;
    private final MarketSnapshotRepository repository;
    private final MarketCache cache;
    private final MarketBreadthService breadthService;
    private final IndexPercentileEngine percentileEngine;
    private final MarketProperties properties;
    private final RedisLuaRateLimiter rateLimiter;
    private final ExecutorService executor;
    private final ZoneId zone;

    public MarketService(MarketUpstreamGateway gateway,
                         MarketSnapshotRepository repository,
                         MarketCache cache,
                         MarketBreadthService breadthService,
                         IndexPercentileEngine percentileEngine,
                         MarketProperties properties,
                         RedisLuaRateLimiter rateLimiter,
                         @Qualifier("marketUpstreamExecutor") ExecutorService executor) {
        this.gateway = gateway;
        this.repository = repository;
        this.cache = cache;
        this.breadthService = breadthService;
        this.percentileEngine = percentileEngine;
        this.properties = properties;
        this.rateLimiter = rateLimiter;
        this.executor = executor;
        this.zone = ZoneId.of(properties.getTimezone());
    }

    // ------------------------------------------------------------------ public API

    public MarketOverviewView overview() {
        CompletableFuture<MarketSectionView<List<IndexQuoteView>>> indicesFuture =
                CompletableFuture.supplyAsync(() -> indicesSection(false), executor);
        CompletableFuture<MarketSectionView<MarketBreadthView>> breadthFuture =
                CompletableFuture.supplyAsync(() -> breadthSection(false), executor);
        CompletableFuture<MarketSectionView<MarketSectorView>> sectorsFuture =
                CompletableFuture.supplyAsync(() -> sectorsSection(false), executor);

        MarketSectionView<List<IndexQuoteView>> indices = indicesFuture.join();
        MarketSectionView<MarketBreadthView> breadth = breadthFuture.join();
        MarketSectionView<MarketSectorView> sectors = sectorsFuture.join();
        MarketSectionView<List<IndexQuoteView>> external = externalSection(indices);
        MarketSectionView<List<IndexValuationView>> valuations = valuationsSection();
        MarketSectionView<MarketCoverageView> coverage =
                coverageSection(indices, external, valuations, breadth, sectors);
        return new MarketOverviewView(LocalDateTime.now(zone).toString(), cache.sessionOpen(),
                indices, external, valuations, breadth, sectors, coverage);
    }

    public IndexValuationView valuationPercentile(String code, String window, boolean refresh) {
        IndexCatalog.IndexMeta meta = IndexCatalog.find(code)
                .orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_ERROR, "不支持的指数代码：" + code));
        int years = parseWindow(window);
        return buildValuation(meta, years, refresh);
    }

    /** Forces a snapshot refresh for the caller, throttled by a Redis Lua window. */
    public MarketOverviewView refresh(Long userId) {
        if (!rateLimiter.tryAcquire(REFRESH_KEY_PREFIX + userId,
                properties.getRefreshLimit(), properties.refreshWindow())) {
            throw new BusinessException(ErrorCode.RATE_LIMITED, "市场数据刷新过于频繁，请稍后再试");
        }
        CompletableFuture.allOf(
                CompletableFuture.runAsync(this::syncIndices, executor),
                CompletableFuture.runAsync(this::syncBreadth, executor),
                CompletableFuture.runAsync(this::syncSectors, executor),
                CompletableFuture.runAsync(this::syncValuations, executor)
        ).join();
        return overview();
    }

    // ------------------------------------------------------------------ sync entry points

    public void syncIndices() {
        indicesSection(true);
    }

    public void syncBreadth() {
        breadthSection(true);
    }

    public void syncSectors() {
        sectorsSection(true);
    }

    /** Valuation series are daily data: only a series older than 12h is refetched. */
    public void syncValuations() {
        List<CompletableFuture<Void>> tasks = new ArrayList<>();
        for (IndexCatalog.IndexMeta meta : IndexCatalog.domestic()) {
            if (valuationStale(meta.code())) {
                tasks.add(CompletableFuture.runAsync(
                        () -> buildValuation(meta, properties.getValuationYears(), true), executor));
            }
        }
        if (!tasks.isEmpty()) {
            CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).join();
        }
    }

    // ------------------------------------------------------------------ sections

    private MarketSectionView<List<IndexQuoteView>> indicesSection(boolean force) {
        if (!force) {
            Optional<MarketSectionView<List<IndexQuoteView>>> cached = cache.get(SECTION_INDICES, INDICES_TYPE);
            if (cached.isPresent()) {
                return cached.get();
            }
        }
        try {
            List<IndexQuoteView> items = gateway.indices(IndexCatalog.codes());
            if (items.stream().noneMatch(item -> item.last() != null)) {
                return rememberDegraded(SECTION_INDICES, degradeIndices("index_quote_unavailable"));
            }
            repository.replaceIndexQuotes(items, SOURCE_TENCENT, LocalDateTime.now(zone));
            MarketSectionView<List<IndexQuoteView>> section =
                    MarketSectionView.ok(items, latestAsOf(items), null, SOURCE_TENCENT);
            cache.put(SECTION_INDICES, section);
            cache.putLastGood(SECTION_INDICES, section);
            return section;
        } catch (RuntimeException ex) {
            log.warn("index snapshot failed: {}", ex.toString());
            return rememberDegraded(SECTION_INDICES, degradeIndices(
                    ex.getMessage() == null ? "index_quote_unavailable" : ex.getMessage()));
        }
    }

    /**
     * 记录一次段级降级结果（短 TTL）：上游持续不可用时，后续请求直接复用这份真实的
     * 降级视图，而不是每人都排队等一次超时。状态、原因、last-good 数据都不改写。
     */
    private <T> MarketSectionView<T> rememberDegraded(String section, MarketSectionView<T> view) {
        cache.putDegraded(section, view);
        return view;
    }

    private MarketSectionView<List<IndexQuoteView>> degradeIndices(String error) {
        Optional<MarketSectionView<List<IndexQuoteView>>> lastGood =
                cache.getLastGood(SECTION_INDICES, INDICES_TYPE);
        if (lastGood.isPresent()) {
            MarketSectionView<List<IndexQuoteView>> section = lastGood.get();
            return new MarketSectionView<>(section.status(), true, section.asOf(), section.tradeDate(),
                    section.source(), error, section.data());
        }
        Optional<MarketSnapshotRepository.IndexSnapshot> snapshot = repository.loadIndexQuotes();
        if (snapshot.isPresent()) {
            MarketSnapshotRepository.IndexSnapshot stored = snapshot.get();
            return MarketSectionView.stale(stored.items(), latestAsOf(stored.items()), null,
                    stored.source() == null ? SOURCE_TENCENT : stored.source(), error);
        }
        return MarketSectionView.down(error, SOURCE_TENCENT);
    }

    private MarketSectionView<List<IndexQuoteView>> externalSection(
            MarketSectionView<List<IndexQuoteView>> indices) {
        if (indices.data() == null) {
            return MarketSectionView.down(indices.error(), indices.source());
        }
        List<IndexQuoteView> external = indices.data().stream()
                .filter(item -> !IndexCatalog.REGION_CN.equals(item.region()))
                .toList();
        return new MarketSectionView<>(indices.status(), indices.stale(), indices.asOf(), null,
                indices.source(), indices.error(), external);
    }

    private MarketSectionView<List<IndexValuationView>> valuationsSection() {
        List<IndexValuationView> views = new ArrayList<>();
        boolean anyOk = false;
        boolean anyNoSource = false;
        boolean stale = false;
        String latestTradeDate = null;
        for (IndexCatalog.IndexMeta meta : IndexCatalog.domestic()) {
            IndexValuationView view = buildValuation(meta, properties.getValuationYears(), false);
            views.add(view);
            anyOk |= MarketSectionView.STATUS_OK.equals(view.status());
            anyNoSource |= MarketSectionView.STATUS_NO_SOURCE.equals(view.status());
            stale |= valuationStale(meta.code());
            if (view.latestTradeDate() != null
                    && (latestTradeDate == null || view.latestTradeDate().compareTo(latestTradeDate) > 0)) {
                latestTradeDate = view.latestTradeDate();
            }
        }
        String status = anyOk ? MarketSectionView.STATUS_OK
                : (anyNoSource ? MarketSectionView.STATUS_NO_SOURCE : MarketSectionView.STATUS_MISSING);
        return new MarketSectionView<>(status, stale, null, latestTradeDate, SOURCE_CSINDEX, null, views);
    }

    private MarketSectionView<MarketBreadthView> breadthSection(boolean force) {
        if (!force) {
            Optional<MarketSectionView<MarketBreadthView>> cached = cache.get(SECTION_BREADTH, BREADTH_TYPE);
            if (cached.isPresent()) {
                return cached.get();
            }
        }
        String tradeDate = currentOrLastTradingDay().toString();
        try {
            MarketUpstreamGateway.BreadthUpstream upstream = gateway.breadth(tradeDate);
            MarketBreadthService.Validated validated = breadthService.validate(upstream);
            if (validated.view() == null) {
                return rememberDegraded(SECTION_BREADTH, degradeBreadth(validated.error()));
            }
            MarketBreadthView view = validated.view();
            String day = view.tradeDate() == null ? tradeDate : view.tradeDate();
            String asOf = (upstream.asOf() != null && upstream.asOf().contains("T"))
                    ? upstream.asOf()
                    : java.time.OffsetDateTime.now(zone).withNano(0).toString();
            repository.replaceBreadth(new MarketSnapshotRepository.BreadthSnapshot(day, view.total(),
                    view.up(), view.down(), view.flat(), view.unknown(), view.limitUp(),
                    view.limitDown(), view.method(), upstream.source() == null ? SOURCE_EASTMONEY
                    : upstream.source(), LocalDateTime.now(zone)));
            MarketSectionView<MarketBreadthView> section = new MarketSectionView<>(
                    MarketSectionView.STATUS_OK, false, asOf, day,
                    upstream.source() == null ? SOURCE_EASTMONEY : upstream.source(),
                    upstream.error(), view);
            cache.put(SECTION_BREADTH, section);
            cache.putLastGood(SECTION_BREADTH, section);
            return section;
        } catch (RuntimeException ex) {
            log.warn("breadth snapshot failed: {}", ex.toString());
            return rememberDegraded(SECTION_BREADTH, degradeBreadth(
                    ex.getMessage() == null ? "breadth_unavailable" : ex.getMessage()));
        }
    }

    private MarketSectionView<MarketBreadthView> degradeBreadth(String error) {
        Optional<MarketSectionView<MarketBreadthView>> lastGood = cache.getLastGood(SECTION_BREADTH, BREADTH_TYPE);
        if (lastGood.isPresent()) {
            MarketSectionView<MarketBreadthView> section = lastGood.get();
            return new MarketSectionView<>(section.status(), true, section.asOf(), section.tradeDate(),
                    section.source(), error, section.data());
        }
        Optional<MarketSnapshotRepository.BreadthSnapshot> snapshot = repository.loadLatestBreadth();
        if (snapshot.isPresent()) {
            MarketSnapshotRepository.BreadthSnapshot stored = snapshot.get();
            return MarketSectionView.stale(breadthService.fromSnapshot(stored), stored.tradeDate(),
                    stored.tradeDate(), stored.source() == null ? SOURCE_EASTMONEY : stored.source(), error);
        }
        return MarketSectionView.down(error, SOURCE_EASTMONEY);
    }

    private MarketSectionView<MarketSectorView> sectorsSection(boolean force) {
        if (!force) {
            Optional<MarketSectionView<MarketSectorView>> cached = cache.get(SECTION_SECTORS, SECTORS_TYPE);
            if (cached.isPresent()) {
                return cached.get();
            }
        }
        String tradeDate = currentOrLastTradingDay().toString();
        try {
            MarketUpstreamGateway.SectorUpstream upstream = gateway.sectors(properties.getSectorTop());
            if (upstream.gainers().isEmpty() && upstream.losers().isEmpty() && upstream.inflows().isEmpty()) {
                return rememberDegraded(SECTION_SECTORS, degradeSectors(
                        upstream.error() == null ? "sector_unavailable" : upstream.error()));
            }
            String asOf = (upstream.fetchedAt() != null && upstream.fetchedAt().contains("T"))
                    ? upstream.fetchedAt()
                    : java.time.OffsetDateTime.now(zone).withNano(0).toString();
            MarketSectorView view = new MarketSectorView(tradeDate, upstream.gainers(), upstream.losers(),
                    upstream.inflows());
            repository.replaceSectors(tradeDate, view,
                    upstream.source() == null ? SOURCE_EASTMONEY : upstream.source(), LocalDateTime.now(zone));
            MarketSectionView<MarketSectorView> section = new MarketSectionView<>(
                    MarketSectionView.STATUS_OK, false, asOf, tradeDate,
                    upstream.source() == null ? SOURCE_EASTMONEY : upstream.source(), upstream.error(), view);
            cache.put(SECTION_SECTORS, section);
            cache.putLastGood(SECTION_SECTORS, section);
            return section;
        } catch (RuntimeException ex) {
            log.warn("sector snapshot failed: {}", ex.toString());
            return rememberDegraded(SECTION_SECTORS, degradeSectors(
                    ex.getMessage() == null ? "sector_unavailable" : ex.getMessage()));
        }
    }

    private MarketSectionView<MarketSectorView> degradeSectors(String error) {
        Optional<MarketSectionView<MarketSectorView>> lastGood = cache.getLastGood(SECTION_SECTORS, SECTORS_TYPE);
        if (lastGood.isPresent()) {
            MarketSectionView<MarketSectorView> section = lastGood.get();
            return new MarketSectionView<>(section.status(), true, section.asOf(), section.tradeDate(),
                    section.source(), error, section.data());
        }
        Optional<MarketSnapshotRepository.SectorSnapshot> snapshot = repository.loadSectors(lastTradingDay().toString());
        if (snapshot.isPresent()) {
            MarketSnapshotRepository.SectorSnapshot stored = snapshot.get();
            return MarketSectionView.stale(stored.view(), null, stored.view().tradeDate(),
                    stored.source() == null ? SOURCE_EASTMONEY : stored.source(), error);
        }
        return MarketSectionView.down(error, SOURCE_EASTMONEY);
    }

    private MarketSectionView<MarketCoverageView> coverageSection(
            MarketSectionView<List<IndexQuoteView>> indices,
            MarketSectionView<List<IndexQuoteView>> external,
            MarketSectionView<List<IndexValuationView>> valuations,
            MarketSectionView<MarketBreadthView> breadth,
            MarketSectionView<MarketSectorView> sectors) {
        List<MarketCoverageView.SourceStatus> sources = List.of(
                status("indices", indices), status("external", external),
                status("valuations", valuations), status("breadth", breadth),
                status("sectors", sectors));
        List<String> unavailable = List.of(
                "两融余额：当前数据源暂未开放，未接入",
                "北向资金实时：交易所已停止盘中实时披露，未接入",
                "指数 PB 分位：当前公开数据源仅提供估值倍数，暂不展示 PB 分位",
                "创业板指估值：公开指数源暂未提供历史估值序列");
        return MarketSectionView.ok(new MarketCoverageView(sources, unavailable), null, null, null);
    }

    private static MarketCoverageView.SourceStatus status(String name, MarketSectionView<?> section) {
        return new MarketCoverageView.SourceStatus(name, section.source(), section.status(),
                section.asOf(), section.tradeDate(), section.stale(), section.error());
    }

    // ------------------------------------------------------------------ valuation

    private IndexValuationView buildValuation(IndexCatalog.IndexMeta meta, int years, boolean force) {
        LocalDate cutoff = LocalDate.now(zone).minusYears(years);
        List<IndexValuationView.SeriesPoint> series = repository.loadValuationSeries(meta.code(), cutoff);
        String note = null;
        if (force) {
            try {
                MarketUpstreamGateway.ValuationUpstream upstream =
                        gateway.indexValuation(meta.code(), years);
                if (upstream.items() == null || upstream.items().isEmpty()) {
                    note = "该指数暂未提供公开历史估值序列";
                    cache.putNote(meta.code(), note);
                } else {
                    repository.replaceValuationSeries(meta.code(), upstream.items(),
                            upstream.source() == null ? SOURCE_CSINDEX : upstream.source(),
                            LocalDateTime.now(zone));
                    series = repository.loadValuationSeries(meta.code(), cutoff);
                    cache.clearNote(meta.code());
                }
            } catch (RuntimeException ex) {
                log.warn("index valuation failed for {}: {}", meta.code(), ex.toString());
                note = "估值序列刷新失败：" + (ex.getMessage() == null || ex.getMessage().isBlank()
                        ? "数据源暂不可用" : ex.getMessage());
                cache.putNote(meta.code(), note);
            }
        } else if (series.isEmpty()) {
            note = cache.getNote(meta.code()).orElse("本地暂无估值序列，等待同步或点击刷新");
        }

        IndexPercentileEngine.Result result = percentileEngine.compute(series, cutoff);
        if (note == null && MarketSectionView.STATUS_NO_SOURCE.equals(result.status())) {
            note = "该指数暂未提供公开历史估值序列";
        }
        return new IndexValuationView(meta.code(), meta.name(), years + "y", result.status(),
                result.current(), result.percentile(), result.sampleCount(), result.latestTradeDate(),
                series, note);
    }

    private boolean valuationStale(String indexCode) {
        return repository.latestValuationFetchedAt(indexCode)
                .map(at -> at.isBefore(LocalDateTime.now(zone).minusHours(12)))
                .orElse(true);
    }

    private static int parseWindow(String window) {
        String value = window == null ? "5y" : window.trim().toLowerCase();
        return switch (value) {
            case "1y" -> 1;
            case "3y" -> 3;
            case "5y" -> 5;
            case "10y" -> 10;
            default -> throw new BusinessException(ErrorCode.VALIDATION_ERROR, "不支持的窗口：" + window);
        };
    }

    // ------------------------------------------------------------------ helpers

    private static String latestAsOf(List<IndexQuoteView> items) {
        String latest = null;
        for (IndexQuoteView item : items) {
            if (item.asOf() != null && (latest == null || item.asOf().compareTo(latest) > 0)) {
                latest = item.asOf();
            }
        }
        return latest;
    }

    /**
     * Last completed A-share trading day. Public holidays are not modelled (same caveat as
     * {@code MarketSession}); when the guessed day has no data the source answers with an
     * explicit error instead of a fabricated count.
     */
    private LocalDate lastTradingDay() {
        LocalDate day = LocalDate.now(zone);
        if (LocalTime.now(zone).isBefore(A_SHARE_CLOSE)) {
            day = day.minusDays(1);
        }
        while (day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY) {
            day = day.minusDays(1);
        }
        return day;
    }

    /** Today during weekday trading/post-close hours (>= 09:30 Asia/Shanghai); previous weekday otherwise. */
    private LocalDate currentOrLastTradingDay() {
        LocalDate day = LocalDate.now(zone);
        LocalTime now = LocalTime.now(zone);
        boolean weekend = day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY;
        if (!weekend && now.isBefore(LocalTime.of(9, 30))) {
            day = day.minusDays(1);
        }
        while (day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY) {
            day = day.minusDays(1);
        }
        return day;
    }
}
