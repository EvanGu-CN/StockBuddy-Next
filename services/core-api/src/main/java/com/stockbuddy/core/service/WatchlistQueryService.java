package com.stockbuddy.core.service;

import com.stockbuddy.core.controller.dto.StockTaxonomy;
import com.stockbuddy.core.controller.dto.StockView;
import com.stockbuddy.core.domain.entity.Stock;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Enhanced watchlist query (F-06): filtering by group / tag / keyword, opt-in enrichment and
 * deterministic ordering.
 *
 * <p>Sorting by decision is a server concern: the frontend only sends {@code sort=decision}
 * and never re-implements the zone priority. {@code INVALID} and {@code UNCONFIGURED} rows
 * always sink to the bottom, then the actionable buy hits come first, then waiting rows,
 * then sell hits.
 */
@Service
public class WatchlistQueryService {

    private static final int ZONE_BUY = 0;
    private static final int ZONE_WAITING = 1;
    private static final int ZONE_SELL = 2;
    private static final int ZONE_INVALID = 3;
    private static final int ZONE_UNCONFIGURED = 4;

    private final WatchlistService watchlistService;
    private final GroupTagService groupTagService;
    private final WatchlistEnrichmentService enrichmentService;

    public WatchlistQueryService(WatchlistService watchlistService, GroupTagService groupTagService,
                                 WatchlistEnrichmentService enrichmentService) {
        this.watchlistService = watchlistService;
        this.groupTagService = groupTagService;
        this.enrichmentService = enrichmentService;
    }

    public List<StockView> list(Long userId, WatchlistQuery query) {
        WatchlistQuery safeQuery = query == null ? WatchlistQuery.none() : query;
        List<Stock> stocks = watchlistService.activeStocks(userId);
        Map<Long, StockTaxonomy> taxonomy = groupTagService.taxonomyByStock(userId);

        if (safeQuery.groupId() != null) {
            groupTagService.assertGroupOwned(userId, safeQuery.groupId());
            stocks = stocks.stream()
                    .filter(stock -> containsGroup(taxonomy.get(stock.getId()), safeQuery.groupId()))
                    .toList();
        }
        if (safeQuery.tagId() != null) {
            groupTagService.assertTagOwned(userId, safeQuery.tagId());
            stocks = stocks.stream()
                    .filter(stock -> containsTag(taxonomy.get(stock.getId()), safeQuery.tagId()))
                    .toList();
        }
        if (safeQuery.q() != null) {
            String needle = safeQuery.q().toLowerCase(Locale.ROOT);
            stocks = stocks.stream()
                    .filter(stock -> matchesKeyword(stock, needle))
                    .toList();
        }

        Map<Long, WatchlistEnrichment> enrichment =
                enrichmentService.enrich(userId, stocks, safeQuery);
        List<StockView> views = new ArrayList<>(stocks.size());
        for (Stock stock : stocks) {
            views.add(StockViewAssembler.assemble(stock,
                    taxonomy.getOrDefault(stock.getId(), StockTaxonomy.EMPTY),
                    enrichment.getOrDefault(stock.getId(), WatchlistEnrichment.EMPTY)));
        }
        views.sort(comparator(safeQuery.sort()));
        return views;
    }

    private boolean containsGroup(StockTaxonomy taxonomy, Long groupId) {
        return taxonomy != null && taxonomy.groups().stream().anyMatch(group -> groupId.equals(group.id()));
    }

    private boolean containsTag(StockTaxonomy taxonomy, Long tagId) {
        return taxonomy != null && taxonomy.tags().stream().anyMatch(tag -> tagId.equals(tag.id()));
    }

    private boolean matchesKeyword(Stock stock, String needle) {
        String name = stock.getName() == null ? "" : stock.getName().toLowerCase(Locale.ROOT);
        String secid = stock.getSecid() == null ? "" : stock.getSecid().toLowerCase(Locale.ROOT);
        return name.contains(needle) || secid.contains(needle);
    }

    private Comparator<StockView> comparator(String sort) {
        if (WatchlistQuery.SORT_NAME.equals(sort)) {
            return Comparator.comparing(StockView::name, Comparator.nullsLast(String::compareToIgnoreCase))
                    .thenComparing(StockView::id);
        }
        if (WatchlistQuery.SORT_UPDATED.equals(sort)) {
            return Comparator.comparing(StockView::updatedAt,
                            Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(StockView::id, Comparator.reverseOrder());
        }
        if (WatchlistQuery.SORT_DECISION.equals(sort)) {
            return Comparator.comparingInt(this::zonePriority)
                    .thenComparingInt(this::tierRank)
                    .thenComparing(StockView::id);
        }
        return Comparator.comparing(StockView::id);
    }

    private int zonePriority(StockView view) {
        String zone = view.decision() == null ? null : view.decision().zone();
        if (zone == null) {
            return ZONE_UNCONFIGURED;
        }
        return switch (zone) {
            case "BUY_TRIGGERED" -> ZONE_BUY;
            case "WAITING" -> ZONE_WAITING;
            case "SELL_TRIGGERED" -> ZONE_SELL;
            case "UNCONFIGURED" -> ZONE_UNCONFIGURED;
            default -> ZONE_INVALID;
        };
    }

    /**
     * Within a zone the row closest to a deeper actionable level comes first:
     * buy rank {@code buyCount - tier}, sell rank {@code sellCount - tier}, waiting rows
     * after every triggered buy but before every sell hit.
     */
    private int tierRank(StockView view) {
        if (view.decision() == null || view.decision().tier() == null) {
            return view.buyLevelsCount();
        }
        int tier = view.decision().tier();
        String zone = view.decision().zone();
        if ("BUY_TRIGGERED".equals(zone)) {
            return view.buyLevelsCount() - tier;
        }
        if ("SELL_TRIGGERED".equals(zone)) {
            return view.sellLevelsCount() - tier;
        }
        return view.buyLevelsCount();
    }
}
