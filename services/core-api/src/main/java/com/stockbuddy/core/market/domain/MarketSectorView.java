package com.stockbuddy.core.market.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.List;

/**
 * Industry boards for one trading day: top gainers, top losers and top main-capital inflow.
 * Board codes come from the eastmoney board market ({@code f13=90}) and are never stock
 * {@code secid}s.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record MarketSectorView(String tradeDate,
                               List<SectorRow> gainers,
                               List<SectorRow> losers,
                               List<SectorRow> inflows) {

    public record SectorRow(String code,
                            String name,
                            Integer rank,
                            BigDecimal last,
                            BigDecimal changePct,
                            BigDecimal marketCap,
                            BigDecimal mainNetInflow) {
    }

    public MarketSectorView {
        gainers = gainers == null ? List.of() : List.copyOf(gainers);
        losers = losers == null ? List.of() : List.copyOf(losers);
        inflows = inflows == null ? List.of() : List.copyOf(inflows);
    }
}
