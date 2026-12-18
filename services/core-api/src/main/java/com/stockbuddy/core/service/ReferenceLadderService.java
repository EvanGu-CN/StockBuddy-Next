package com.stockbuddy.core.service;

import com.stockbuddy.core.domain.engine.LadderSettings;
import com.stockbuddy.core.domain.engine.ReferenceLadderEngine;
import com.stockbuddy.core.domain.engine.ScenarioJsonReader;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.settings.service.SettingsService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * Wires a stored valuation into the §7.3 reference ladder: scenario JSON, uncertainty,
 * generation date and the system parameters all come from
 * {@link SettingsService#ladderSettings()}.
 *
 * <p>Returns the engine result untouched — including explicit reject codes — so every caller
 * (price references, valuation list, explicit apply) refuses to output a ladder under the
 * same conditions instead of each inventing its own fallback.
 */
@Service
public class ReferenceLadderService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final ReferenceLadderEngine engine;
    private final ScenarioJsonReader scenarioReader;
    private final SettingsService settingsService;

    public ReferenceLadderService(ReferenceLadderEngine engine, ScenarioJsonReader scenarioReader,
                                  SettingsService settingsService) {
        this.engine = engine;
        this.scenarioReader = scenarioReader;
        this.settingsService = settingsService;
    }

    public ReferenceLadderEngine.LadderResult fromValuation(AiValuation valuation, BigDecimal currentPrice) {
        if (valuation == null) {
            return ReferenceLadderEngine.LadderResult.rejected(
                    ReferenceLadderEngine.SCENARIO_MISSING, java.util.List.of("缺少估值结果"));
        }
        return fromValuation(valuation, currentPrice, LocalDate.now(ZONE));
    }

    public ReferenceLadderEngine.LadderResult fromValuation(AiValuation valuation, BigDecimal currentPrice,
                                                            LocalDate today) {
        if (valuation == null) {
            return ReferenceLadderEngine.LadderResult.rejected(
                    ReferenceLadderEngine.SCENARIO_MISSING, java.util.List.of("缺少估值结果"));
        }
        return derive(valuation.getMarket(), valuation.getCurrency(), valuation.getWeightedValue(),
                valuation.getUncertainty(), valuation.getScenariosJson(), valuation.getDataAsOf(),
                currentPrice, today);
    }

    public ReferenceLadderEngine.LadderResult derive(String market, String currency, BigDecimal weightedValue,
                                                     String uncertainty, String scenariosJson,
                                                     LocalDate dataAsOf, BigDecimal currentPrice,
                                                     LocalDate today) {
        LadderSettings settings = settingsService.ladderSettings();
        ScenarioJsonReader.Scenarios scenarios = scenarioReader.read(scenariosJson);
        ReferenceLadderEngine.LadderRequest request = new ReferenceLadderEngine.LadderRequest(
                market, currency, weightedValue, uncertainty,
                scenarios.bear(), scenarios.base(), scenarios.bull(),
                dataAsOf, today, currentPrice,
                settings.buyCount(), settings.sellCount(), settings);
        return engine.derive(request);
    }
}
