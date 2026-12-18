package com.stockbuddy.core.company.service;

import com.stockbuddy.core.company.client.CompanyMarketDataGateway;
import com.stockbuddy.core.company.config.CompanyProperties;
import com.stockbuddy.core.domain.entity.ValuationSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Ensures a usable PE/PB history window, refreshing from Python when the local copy is
 * missing or older than the TTL.
 *
 * <p>Failure is never fatal: whatever is already persisted is returned. An HK entity has
 * no upstream series at all (the provider answers {@code valuation_history_unavailable}),
 * so its history stays empty and the PE/PB blocks report {@code missing} — the A-share
 * series is never lent to an H-share entity.
 */
@Service
public class ValuationHistoryService {

    private static final Logger log = LoggerFactory.getLogger(ValuationHistoryService.class);

    private final ValuationHistoryStore store;
    private final CompanyMarketDataGateway gateway;
    private final CompanyProperties properties;

    public ValuationHistoryService(ValuationHistoryStore store, CompanyMarketDataGateway gateway,
                                   CompanyProperties properties) {
        this.store = store;
        this.gateway = gateway;
        this.properties = properties;
    }

    public List<ValuationSnapshot> series(String market, String secid, int years) {
        LocalDate cutoff = LocalDate.now().minusYears(Math.max(1, years)).minusDays(7);
        List<ValuationSnapshot> local = store.load(market, secid, cutoff);

        boolean enough = local.size() >= properties.getPriceReference().getMinSamples();
        if (enough && store.fresh(local)) {
            return local;
        }
        try {
            List<ValuationSnapshot> fetched = gateway.valuationHistory(market, secid, years);
            if (fetched.isEmpty()) {
                return local;
            }
            store.replaceWindow(market, secid, dedupe(fetched));
            return store.load(market, secid, cutoff);
        } catch (RuntimeException ex) {
            log.warn("valuation history upstream unavailable for {}:{}: {}", market, secid, ex.toString());
            return local;
        }
    }

    /** Upstream pages can overlap; the natural key keeps the newest value per trade date. */
    private List<ValuationSnapshot> dedupe(List<ValuationSnapshot> rows) {
        return rows.stream()
                .collect(Collectors.toMap(
                        row -> row.getTradeDate() + "|" + row.getMarket() + "|" + row.getSecid(),
                        Function.identity(),
                        (first, second) -> first,
                        java.util.LinkedHashMap::new))
                .values()
                .stream()
                .toList();
    }
}
