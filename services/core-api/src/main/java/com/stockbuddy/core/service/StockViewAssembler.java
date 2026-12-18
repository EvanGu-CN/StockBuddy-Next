package com.stockbuddy.core.service;

import com.stockbuddy.core.controller.dto.StockTaxonomy;
import com.stockbuddy.core.controller.dto.StockView;
import com.stockbuddy.core.domain.entity.Stock;

/**
 * Single place that turns a {@link Stock} row plus taxonomy / optional enrichment into the
 * public {@link StockView}. Keeping it in one helper guarantees that create/update/list all
 * emit the exact same field set after F-06.
 */
public final class StockViewAssembler {

    private StockViewAssembler() {
    }

    public static StockView assemble(Stock stock, StockTaxonomy taxonomy, WatchlistEnrichment enrichment) {
        StockTaxonomy safeTaxonomy = taxonomy == null ? StockTaxonomy.EMPTY : taxonomy;
        WatchlistEnrichment safeEnrichment = enrichment == null ? WatchlistEnrichment.EMPTY : enrichment;
        String primaryGroup = safeTaxonomy.groups().isEmpty() ? null : safeTaxonomy.groups().get(0).name();
        return new StockView(stock.getId(), stock.getName(), stock.getMarket(), stock.getSecid(),
                stock.getCurrency(), primaryGroup, stock.getBuyLevelsCount(), stock.getSellLevelsCount(),
                stock.getBuyPrice1(), stock.getBuyPrice2(), stock.getBuyPrice3(),
                stock.getBuyPrice4(), stock.getBuyPrice5(),
                stock.getSellPrice1(), stock.getSellPrice2(), stock.getSellPrice3(),
                stock.getSellPrice4(), stock.getSellPrice5(),
                stock.getCreatedAt(), stock.getUpdatedAt(), safeTaxonomy.groups(), safeTaxonomy.tags(),
                safeEnrichment.quote(), safeEnrichment.decision(), safeEnrichment.tradingSpace(),
                safeEnrichment.financeReview(), safeEnrichment.aiGapPct(), safeEnrichment.latestValuation());
    }
}
