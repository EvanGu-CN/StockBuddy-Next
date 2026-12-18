package com.stockbuddy.core.company.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.stockbuddy.core.domain.entity.FundamentalSnapshot;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * One report period exposed to the client. Every numeric member is a plain decimal
 * string and is {@code null} when upstream omits it.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record FundamentalPeriodView(Long id,
                                    String reportDate,
                                    String reportType,
                                    String currency,
                                    String revenue,
                                    String netProfit,
                                    String roe,
                                    String eps,
                                    String bvps,
                                    String revenueYoy,
                                    String profitYoy,
                                    String source,
                                    String fetchedAt) {

    public static FundamentalPeriodView of(FundamentalSnapshot snapshot) {
        return new FundamentalPeriodView(
                snapshot.getId(),
                text(snapshot.getReportDate()),
                snapshot.getReportType(),
                snapshot.getCurrency(),
                plain(snapshot.getRevenue()),
                plain(snapshot.getNetProfit()),
                plain(snapshot.getRoe()),
                plain(snapshot.getEps()),
                plain(snapshot.getBvps()),
                plain(snapshot.getRevenueYoy()),
                plain(snapshot.getProfitYoy()),
                snapshot.getSource(),
                text(snapshot.getFetchedAt()));
    }

    /** Raw upstream row (already normalised by the Python adapter) before it is persisted. */
    public static FundamentalPeriodView fromUpstream(Map<String, Object> row) {
        return new FundamentalPeriodView(null,
                text(row.get("reportDate")),
                text(row.get("reportType")),
                text(row.get("currency")),
                decimal(row.get("revenue")),
                decimal(row.get("netProfit")),
                decimal(row.get("roe")),
                decimal(row.get("eps")),
                decimal(row.get("bvps")),
                decimal(row.get("revenueYoy")),
                decimal(row.get("profitYoy")),
                text(row.get("source")),
                null);
    }

    public boolean usable() {
        return reportDate != null && reportType != null;
    }

    private static String plain(BigDecimal value) {
        return value == null ? null : value.toPlainString();
    }

    private static String decimal(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal bigDecimal) {
            return bigDecimal.toPlainString();
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty() || "-".equals(text) || "--".equals(text)) {
            return null;
        }
        try {
            return new BigDecimal(text).toPlainString();
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static String text(LocalDate value) {
        return value == null ? null : value.toString();
    }

    private static String text(LocalDateTime value) {
        return value == null ? null : value.toString();
    }
}
