package com.stockbuddy.core.market.service;

import com.stockbuddy.core.market.config.MarketProperties;
import com.stockbuddy.core.market.domain.IndexQuoteView;
import com.stockbuddy.core.market.domain.IndexValuationView;
import com.stockbuddy.core.market.domain.MarketBreadthView;
import com.stockbuddy.core.market.domain.MarketSectorView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Persistence for the market snapshots (Flyway V15).
 *
 * <p>These tables hold public objective data, so there is no {@code user_id}: every logged-in
 * user sees the same snapshot. All SQL is parameterised and every write is a delete + insert
 * inside one transaction, so a reader never sees a half-written snapshot.
 */
@Repository
public class MarketSnapshotRepository {

    public record IndexSnapshot(List<IndexQuoteView> items, String source, LocalDateTime fetchedAt) {
    }

    public record BreadthSnapshot(String tradeDate, Integer total, Integer up, Integer down, Integer flat,
                                  Integer unknown, Integer limitUp, Integer limitDown, String method,
                                  String source, LocalDateTime fetchedAt) {
    }

    public record SectorSnapshot(MarketSectorView view, String source, LocalDateTime fetchedAt) {
    }

    private static final DateTimeFormatter OFFSET_FORMAT = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private final JdbcTemplate jdbc;
    private final ZoneId zone;

    public MarketSnapshotRepository(JdbcTemplate jdbc, MarketProperties properties) {
        this.jdbc = jdbc;
        this.zone = ZoneId.of(properties.getTimezone());
    }

    // ------------------------------------------------------------------ index quotes

    @Transactional
    public void replaceIndexQuotes(List<IndexQuoteView> items, String source, LocalDateTime fetchedAt) {
        if (items.isEmpty()) {
            return;
        }
        for (IndexQuoteView item : items) {
            jdbc.update("DELETE FROM market_index_quotes WHERE index_code = ?", item.code());
        }
        jdbc.batchUpdate("""
                INSERT INTO market_index_quotes (index_code, em_secid, region, name, currency,
                        last_price, change_amt, change_pct, open_price, high_price, low_price,
                        prev_close, turnover, as_of, source, fetched_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, items, items.size(), (ps, item) -> {
            ps.setString(1, item.code());
            ps.setString(2, item.emSecid());
            ps.setString(3, item.region());
            ps.setString(4, item.name());
            ps.setString(5, item.currency());
            ps.setObject(6, item.last());
            ps.setObject(7, item.change());
            ps.setObject(8, item.changePct());
            ps.setObject(9, item.open());
            ps.setObject(10, item.high());
            ps.setObject(11, item.low());
            ps.setObject(12, item.prevClose());
            ps.setObject(13, item.turnover());
            ps.setObject(14, parseDateTime(item.asOf()));
            ps.setString(15, source);
            ps.setObject(16, fetchedAt);
        });
    }

    public Optional<IndexSnapshot> loadIndexQuotes() {
        List<IndexQuoteView> items = new ArrayList<>();
        String[] source = new String[1];
        LocalDateTime[] fetchedAt = new LocalDateTime[1];
        jdbc.query("""
                SELECT index_code, em_secid, region, name, currency, last_price, change_amt,
                       change_pct, open_price, high_price, low_price, prev_close, turnover,
                       as_of, source, fetched_at
                FROM market_index_quotes
                ORDER BY index_code
                """, (RowMapper<Void>) (rs, rowNum) -> {
            items.add(new IndexQuoteView(rs.getString("index_code"), rs.getString("em_secid"),
                    rs.getString("region"), rs.getString("name"), rs.getString("currency"),
                    rs.getBigDecimal("last_price"), rs.getBigDecimal("change_amt"),
                    rs.getBigDecimal("change_pct"), rs.getBigDecimal("open_price"),
                    rs.getBigDecimal("high_price"), rs.getBigDecimal("low_price"),
                    rs.getBigDecimal("prev_close"), rs.getBigDecimal("turnover"),
                    formatDateTime(rs.getObject("as_of", LocalDateTime.class)), null));
            source[0] = rs.getString("source");
            fetchedAt[0] = rs.getObject("fetched_at", LocalDateTime.class);
            return null;
        });
        if (items.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new IndexSnapshot(items, source[0], fetchedAt[0]));
    }

    // ------------------------------------------------------------------ index valuation

    @Transactional
    public void replaceValuationSeries(String indexCode, List<IndexValuationView.SeriesPoint> points,
                                       String source, LocalDateTime fetchedAt) {
        jdbc.update("DELETE FROM index_valuation_daily WHERE index_code = ?", indexCode);
        if (points.isEmpty()) {
            return;
        }
        jdbc.batchUpdate("""
                INSERT INTO index_valuation_daily (index_code, trade_date, close_price, peg,
                        source, fetched_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, points, points.size(), (ps, point) -> {
            ps.setString(1, indexCode);
            ps.setObject(2, parseDate(point.tradeDate()));
            ps.setObject(3, point.close());
            ps.setObject(4, point.peg());
            ps.setString(5, source);
            ps.setObject(6, fetchedAt);
        });
    }

    public List<IndexValuationView.SeriesPoint> loadValuationSeries(String indexCode, LocalDate cutoff) {
        return jdbc.query("""
                SELECT trade_date, close_price, peg
                FROM index_valuation_daily
                WHERE index_code = ? AND trade_date >= ?
                ORDER BY trade_date DESC
                """, (rs, rowNum) -> new IndexValuationView.SeriesPoint(
                        String.valueOf(rs.getObject("trade_date", LocalDate.class)),
                        rs.getBigDecimal("close_price"), rs.getBigDecimal("peg")),
                indexCode, cutoff);
    }

    public Optional<LocalDateTime> latestValuationFetchedAt(String indexCode) {
        List<LocalDateTime> rows = jdbc.query("""
                SELECT MAX(fetched_at) AS fetched_at FROM index_valuation_daily WHERE index_code = ?
                """, (rs, rowNum) -> rs.getObject("fetched_at", LocalDateTime.class), indexCode);
        return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.get(0));
    }

    // ------------------------------------------------------------------ breadth

    @Transactional
    public void replaceBreadth(BreadthSnapshot snapshot) {
        jdbc.update("DELETE FROM market_breadth_daily WHERE trade_date = ?",
                parseDate(snapshot.tradeDate()));
        jdbc.update("""
                INSERT INTO market_breadth_daily (trade_date, total_count, up_count, down_count,
                        flat_count, unknown_count, limit_up, limit_down, method, source, fetched_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, parseDate(snapshot.tradeDate()), snapshot.total(), snapshot.up(), snapshot.down(),
                snapshot.flat(), snapshot.unknown(), snapshot.limitUp(), snapshot.limitDown(),
                snapshot.method(), snapshot.source(), snapshot.fetchedAt());
    }

    public Optional<BreadthSnapshot> loadLatestBreadth() {
        List<BreadthSnapshot> rows = jdbc.query("""
                SELECT trade_date, total_count, up_count, down_count, flat_count, unknown_count,
                       limit_up, limit_down, method, source, fetched_at
                FROM market_breadth_daily
                ORDER BY trade_date DESC
                LIMIT 1
                """, (rs, rowNum) -> new BreadthSnapshot(
                        String.valueOf(rs.getObject("trade_date", LocalDate.class)),
                        integerOrNull(rs, "total_count"), integerOrNull(rs, "up_count"),
                        integerOrNull(rs, "down_count"), integerOrNull(rs, "flat_count"),
                        integerOrNull(rs, "unknown_count"), integerOrNull(rs, "limit_up"),
                        integerOrNull(rs, "limit_down"), rs.getString("method"),
                        rs.getString("source"), rs.getObject("fetched_at", LocalDateTime.class)));
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    // ------------------------------------------------------------------ sectors

    @Transactional
    public void replaceSectors(String tradeDate, MarketSectorView view, String source,
                               LocalDateTime fetchedAt) {
        LocalDate day = parseDate(tradeDate);
        jdbc.update("DELETE FROM market_sector_daily WHERE trade_date = ?", day);
        List<Object[]> rows = new ArrayList<>();
        for (MarketSectorView.SectorRow row : view.gainers()) {
            rows.add(new Object[]{day, row.code(), row.name(), "GAINER", row.rank(), row.last(),
                    row.changePct(), row.marketCap(), row.mainNetInflow(), source, fetchedAt});
        }
        for (MarketSectorView.SectorRow row : view.losers()) {
            rows.add(new Object[]{day, row.code(), row.name(), "LOSER", row.rank(), row.last(),
                    row.changePct(), row.marketCap(), row.mainNetInflow(), source, fetchedAt});
        }
        for (MarketSectorView.SectorRow row : view.inflows()) {
            rows.add(new Object[]{day, row.code(), row.name(), "INFLOW", row.rank(), row.last(),
                    row.changePct(), row.marketCap(), row.mainNetInflow(), source, fetchedAt});
        }
        if (rows.isEmpty()) {
            return;
        }
        jdbc.batchUpdate("""
                INSERT INTO market_sector_daily (trade_date, sector_code, sector_name, kind, rank_no,
                        last_price, change_pct, market_cap, main_net_inflow, source, fetched_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, rows);
    }

    public Optional<SectorSnapshot> loadSectors(String tradeDate) {
        LocalDate day = parseDate(tradeDate);
        List<MarketSectorView.SectorRow> gainers = new ArrayList<>();
        List<MarketSectorView.SectorRow> losers = new ArrayList<>();
        List<MarketSectorView.SectorRow> inflows = new ArrayList<>();
        String[] source = new String[1];
        LocalDateTime[] fetchedAt = new LocalDateTime[1];
        jdbc.query("""
                SELECT sector_code, sector_name, kind, rank_no, last_price, change_pct, market_cap,
                       main_net_inflow, source, fetched_at
                FROM market_sector_daily
                WHERE trade_date = ?
                ORDER BY kind, rank_no
                """, (RowMapper<Void>) (rs, rowNum) -> {
            MarketSectorView.SectorRow row = new MarketSectorView.SectorRow(
                    rs.getString("sector_code"), rs.getString("sector_name"),
                    integerOrNull(rs, "rank_no"), rs.getBigDecimal("last_price"),
                    rs.getBigDecimal("change_pct"), rs.getBigDecimal("market_cap"),
                    rs.getBigDecimal("main_net_inflow"));
            switch (rs.getString("kind")) {
                case "LOSER" -> losers.add(row);
                case "INFLOW" -> inflows.add(row);
                default -> gainers.add(row);
            }
            source[0] = rs.getString("source");
            fetchedAt[0] = rs.getObject("fetched_at", LocalDateTime.class);
            return null;
        }, day);
        if (gainers.isEmpty() && losers.isEmpty() && inflows.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new SectorSnapshot(
                new MarketSectorView(tradeDate, gainers, losers, inflows), source[0], fetchedAt[0]));
    }

    // ------------------------------------------------------------------ helpers

    private static Integer integerOrNull(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private LocalDate parseDate(String value) {
        return value == null ? null : LocalDate.parse(value.trim());
    }

    private LocalDateTime parseDateTime(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.trim();
        try {
            return OffsetDateTime.parse(text).atZoneSameInstant(zone).toLocalDateTime();
        } catch (RuntimeException ignored) {
            try {
                return LocalDateTime.parse(text);
            } catch (RuntimeException ex) {
                return null;
            }
        }
    }

    private String formatDateTime(LocalDateTime value) {
        return value == null ? null : value.atZone(zone).format(OFFSET_FORMAT);
    }
}
