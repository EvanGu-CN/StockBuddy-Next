package com.stockbuddy.core.domain.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Locale;

/**
 * Reads the {@code ai_valuations.scenarios_json} payload into {@link ReferenceLadderEngine.Scenario}
 * bands.
 *
 * <p>Two shapes are accepted on purpose:
 *
 * <ul>
 *   <li>banded — {@code {"name":"bear","low":..,"mid":..,"high":..}} (the §7.3 contract);</li>
 *   <li>point — {@code {"name":"bear","value":1200}} (what the Phase B two-stage pipeline
 *       emits today), degraded to {@code low = mid = high = value}.</li>
 * </ul>
 *
 * <p>Unknown scenario names are ignored; a missing bear/base/bull stays {@code null} so the
 * engine can reject the valuation with {@code SCENARIO_MISSING} instead of guessing.
 */
@Component
public class ScenarioJsonReader {

    private final ObjectMapper objectMapper;

    public ScenarioJsonReader(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record Scenarios(ReferenceLadderEngine.Scenario bear,
                            ReferenceLadderEngine.Scenario base,
                            ReferenceLadderEngine.Scenario bull) {
    }

    public Scenarios read(String scenariosJson) {
        if (scenariosJson == null || scenariosJson.isBlank()) {
            return new Scenarios(null, null, null);
        }
        JsonNode root = parse(scenariosJson);
        if (root == null) {
            return new Scenarios(null, null, null);
        }
        JsonNode scenarios = root.isArray() ? root : root.path("scenarios");
        if (!scenarios.isArray()) {
            return new Scenarios(null, null, null);
        }
        ReferenceLadderEngine.Scenario bear = null;
        ReferenceLadderEngine.Scenario base = null;
        ReferenceLadderEngine.Scenario bull = null;
        for (JsonNode scenario : scenarios) {
            String name = scenario.path("name").asText("").trim().toLowerCase(Locale.ROOT);
            ReferenceLadderEngine.Scenario parsed = scenario(scenario);
            switch (name) {
                case "bear" -> bear = parsed;
                case "base" -> base = parsed;
                case "bull" -> bull = parsed;
                default -> {
                    // unknown names never land on a band edge
                }
            }
        }
        return new Scenarios(bear, base, bull);
    }

    private ReferenceLadderEngine.Scenario scenario(JsonNode node) {
        BigDecimal low = decimal(node.path("low"));
        BigDecimal mid = decimal(node.path("mid"));
        BigDecimal high = decimal(node.path("high"));
        if (low != null && mid != null && high != null) {
            return new ReferenceLadderEngine.Scenario(low, mid, high);
        }
        BigDecimal value = decimal(node.path("value"));
        return ReferenceLadderEngine.Scenario.point(value);
    }

    private BigDecimal decimal(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        try {
            return node.isNumber() ? node.decimalValue() : new BigDecimal(node.asText().trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private JsonNode parse(String json) {
        try {
            JsonNode node = objectMapper.readTree(json);
            // H2 JSON columns wrap setString payloads as a JSON string scalar; unwrap once.
            if (node != null && node.isTextual()) {
                node = objectMapper.readTree(node.asText());
            }
            return node;
        } catch (Exception ex) {
            return null;
        }
    }
}
