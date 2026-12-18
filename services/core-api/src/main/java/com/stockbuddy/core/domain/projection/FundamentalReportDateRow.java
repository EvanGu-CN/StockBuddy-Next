package com.stockbuddy.core.domain.projection;

import lombok.Data;

import java.time.LocalDate;

/**
 * Projection of the newest report date per {@code (market, secid)} for the watchlist
 * finance-review flag. Kept as a mutable POJO so MyBatis can auto-map
 * {@code report_date -> reportDate} on both MySQL and H2.
 */
@Data
public class FundamentalReportDateRow {

    private String market;

    private String secid;

    private LocalDate reportDate;
}
