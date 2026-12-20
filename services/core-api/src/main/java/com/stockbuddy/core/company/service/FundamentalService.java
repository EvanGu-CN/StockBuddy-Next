package com.stockbuddy.core.company.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.company.client.FundamentalUpstreamGateway;
import com.stockbuddy.core.company.config.CompanyProperties;
import com.stockbuddy.core.company.domain.FinanceReview;
import com.stockbuddy.core.company.domain.FundamentalPeriodView;
import com.stockbuddy.core.company.domain.FundamentalSummaryLine;
import com.stockbuddy.core.company.domain.FundamentalsView;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.domain.entity.FundamentalSnapshot;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.mapper.FundamentalSnapshotMapper;
import com.stockbuddy.core.domain.mapper.StockMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * Fundamental snapshots for the watchlist row.
 *
 * <pre>
 * load own stock (404 when not owned)
 *   ├─ local snapshot fresh  ──▶ serve it
 *   └─ missing / stale / forced ──▶ Python /internal/v1/company/fundamentals
 *                                    ├─ rows  ──▶ idempotent upsert ──▶ serve
 *                                    ├─ empty ──▶ MISSING (keep old rows, stale=true)
 *                                    └─ error ──▶ cached rows + stale, or DOWN
 * </pre>
 *
 * <p>An upsert is keyed by {@code (market, secid, report_date, report_type)}, so repeated
 * refreshes never duplicate a period. A metric upstream does not provide is written as
 * {@code null} — never {@code 0}, never carried over from another period.
 */
@Service
public class FundamentalService {

    private static final Logger log = LoggerFactory.getLogger(FundamentalService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final FundamentalSnapshotMapper snapshotMapper;
    private final StockMapper stockMapper;
    private final FundamentalUpstreamGateway gateway;
    private final FinanceReviewService financeReviewService;
    private final CompanyProperties properties;

    public FundamentalService(FundamentalSnapshotMapper snapshotMapper, StockMapper stockMapper,
                              FundamentalUpstreamGateway gateway, FinanceReviewService financeReviewService,
                              CompanyProperties properties) {
        this.snapshotMapper = snapshotMapper;
        this.stockMapper = stockMapper;
        this.gateway = gateway;
        this.financeReviewService = financeReviewService;
        this.properties = properties;
    }

    public FundamentalsView fundamentals(Long userId, Long stockId, boolean forceRefresh) {
        Stock stock = loadOwned(userId, stockId);
        List<FundamentalSnapshot> rows = loadRows(stock.getMarket(), stock.getSecid());

        boolean stale = false;
        if (forceRefresh || needsRefresh(rows)) {
            try {
                List<FundamentalPeriodView> fetched = gateway.fetch(stock.getMarket(), stock.getSecid(),
                        properties.getMaxPeriods());
                if (fetched.isEmpty()) {
                    stale = !rows.isEmpty();
                } else {
                    persist(stock, fetched);
                    rows = loadRows(stock.getMarket(), stock.getSecid());
                }
            } catch (RuntimeException ex) {
                // upstream (or the breaker) failed: keep whatever is on disk, never 500
                log.warn("fundamentals upstream unavailable for {}:{}: {}",
                        stock.getMarket(), stock.getSecid(), ex.toString());
                if (rows.isEmpty()) {
                    return view(stock, List.of(), FundamentalsView.STATUS_DOWN, false);
                }
                stale = true;
            }
        }

        String status = rows.isEmpty() ? FundamentalsView.STATUS_MISSING : FundamentalsView.STATUS_OK;
        return view(stock, rows, status, stale);
    }

    private boolean needsRefresh(List<FundamentalSnapshot> rows) {
        if (rows.isEmpty()) {
            return true;
        }
        LocalDateTime newest = rows.get(0).getFetchedAt();
        return newest == null || newest.isBefore(LocalDateTime.now(ZONE).minusHours(properties.getFundamentalsTtlHours()));
    }

    /**
     * Idempotent per-period upsert. Each statement is independent, so a partial failure can
     * only leave a few periods slightly older — the next refresh repairs them without creating
     * duplicates, because identity is the natural key rather than the surrogate id.
     */
    void persist(Stock stock, List<FundamentalPeriodView> periods) {
        LocalDateTime now = LocalDateTime.now(ZONE);
        for (FundamentalPeriodView period : periods) {
            if (!period.usable()) {
                continue;
            }
            LocalDate reportDate;
            try {
                reportDate = LocalDate.parse(period.reportDate());
            } catch (RuntimeException ex) {
                continue;
            }
            String reportType = period.reportType();
            FundamentalSnapshot existing = snapshotMapper.selectOne(new LambdaQueryWrapper<FundamentalSnapshot>()
                    .eq(FundamentalSnapshot::getMarket, stock.getMarket())
                    .eq(FundamentalSnapshot::getSecid, stock.getSecid())
                    .eq(FundamentalSnapshot::getReportDate, reportDate)
                    .eq(FundamentalSnapshot::getReportType, reportType));

            FundamentalSnapshot entity = existing == null ? new FundamentalSnapshot() : existing;
            entity.setMarket(stock.getMarket());
            entity.setSecid(stock.getSecid());
            entity.setReportDate(reportDate);
            entity.setReportType(reportType);
            entity.setCurrency(normalizePeriodCurrency(period.currency(), stock.getCurrency()));
            entity.setRevenue(decimal(period.revenue()));
            entity.setNetProfit(decimal(period.netProfit()));
            entity.setRoe(decimal(period.roe()));
            entity.setEps(decimal(period.eps()));
            entity.setBvps(decimal(period.bvps()));
            entity.setRevenueYoy(decimal(period.revenueYoy()));
            entity.setProfitYoy(decimal(period.profitYoy()));
            entity.setSource(period.source() == null || period.source().isBlank() ? "EASTMONEY" : period.source());
            entity.setFetchedAt(fetchedAt(period.fetchedAt(), now));

            if (existing == null) {
                snapshotMapper.insert(entity);
            } else {
                snapshotMapper.updateById(entity);
            }
        }
    }

    public List<FundamentalSnapshot> loadRows(String market, String secid) {
        return snapshotMapper.selectList(new LambdaQueryWrapper<FundamentalSnapshot>()
                .eq(FundamentalSnapshot::getMarket, market)
                .eq(FundamentalSnapshot::getSecid, secid)
                .orderByDesc(FundamentalSnapshot::getReportDate)
                .orderByDesc(FundamentalSnapshot::getId)
                .last("LIMIT " + Math.max(1, properties.getMaxPeriods())));
    }

    private FundamentalsView view(Stock stock, List<FundamentalSnapshot> rows, String status, boolean stale) {
        List<FundamentalPeriodView> periods = rows.stream().map(FundamentalPeriodView::of).toList();
        FundamentalSnapshot latest = rows.isEmpty() ? null : rows.get(0);
        FundamentalPeriodView latestView = latest == null ? null : FundamentalPeriodView.of(latest);
        FinanceReview review = financeReviewService.evaluate(stock,
                latest == null || latest.getReportDate() == null ? null : latest.getReportDate());

        return new FundamentalsView(
                stock.getId(),
                stock.getMarket(),
                stock.getSecid(),
                stock.getName(),
                stock.getCurrency(),
                latest == null ? null : latest.getSource(),
                latest == null || latest.getFetchedAt() == null ? null : latest.getFetchedAt().toString(),
                status,
                stale,
                latestView,
                summary(latest),
                periods,
                review);
    }

    /** The fixed four-line summary: 营业收入 / 归母净利润 / ROE / EPS. */
    private List<FundamentalSummaryLine> summary(FundamentalSnapshot latest) {
        if (latest == null) {
            return List.of();
        }
        List<FundamentalSummaryLine> lines = new ArrayList<>(4);
        lines.add(new FundamentalSummaryLine("revenue", "营业收入",
                plain(latest.getRevenue()), latest.getCurrency(), plain(latest.getRevenueYoy())));
        lines.add(new FundamentalSummaryLine("netProfit", "归母净利润",
                plain(latest.getNetProfit()), latest.getCurrency(), plain(latest.getProfitYoy())));
        lines.add(new FundamentalSummaryLine("roe", "净资产收益率",
                plain(latest.getRoe()), "%", null));
        lines.add(new FundamentalSummaryLine("eps", "每股收益",
                plain(latest.getEps()), latest.getCurrency(), null));
        return lines;
    }

    private Stock loadOwned(Long userId, Long stockId) {
        Stock stock = stockMapper.selectById(stockId);
        if (stock == null || !userId.equals(stock.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "自选股不存在");
        }
        return stock;
    }

    private LocalDateTime fetchedAt(String raw, LocalDateTime fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return OffsetDateTime.parse(raw).atZoneSameInstant(ZONE).toLocalDateTime();
        } catch (RuntimeException ex) {
            try {
                return LocalDateTime.parse(raw);
            } catch (RuntimeException ignored) {
                return fallback;
            }
        }
    }

    private BigDecimal decimal(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String normalizePeriodCurrency(String candidate, String fallback) {
        if (candidate == null || candidate.isBlank()) {
            return fallback;
        }
        String normalized = candidate.trim().toUpperCase();
        return ("CNY".equals(normalized) || "HKD".equals(normalized) || "USD".equals(normalized))
                ? normalized
                : fallback;
    }

    private String plain(BigDecimal value) {
        return value == null ? null : value.toPlainString();
    }
}
