package com.stockbuddy.core.domain.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Server-side deterministic contract validation. The model's arithmetic is never
 * trusted: weighted value is recomputed with BigDecimal and scenario bounds re-checked.
 */
@Component
public class ValuationContractValidator {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private final ObjectMapper objectMapper;

    public ValuationContractValidator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record ContractValidationResult(boolean valid, BigDecimal weightedValue,
                                           String uncertainty, List<String> errors) {
    }

    public ContractValidationResult validate(String valuationJson, String expectedCurrency) {
        List<String> errors = new ArrayList<>();
        JsonNode root;
        try {
            root = objectMapper.readTree(valuationJson);
        } catch (Exception ex) {
            return new ContractValidationResult(false, null, "HIGH", List.of("invalid valuation json"));
        }
        if (root == null || !root.isObject()) {
            return new ContractValidationResult(false, null, "HIGH", List.of("valuation must be an object"));
        }
        rejectForbiddenKeys(root, errors);

        String currency = root.path("currency").asText("");
        if (expectedCurrency != null && !expectedCurrency.equalsIgnoreCase(currency)) {
            errors.add("currency mismatch: expected " + expectedCurrency + " but was " + currency);
        }

        JsonNode scenarios = root.path("scenarios");
        if (!scenarios.isArray() || scenarios.isEmpty()) {
            errors.add("scenarios missing");
            return new ContractValidationResult(false, null, "HIGH", errors);
        }

        BigDecimal weightedSum = BigDecimal.ZERO;
        BigDecimal probabilitySum = BigDecimal.ZERO;
        ScenarioBand bear = null;
        ScenarioBand base = null;
        ScenarioBand bull = null;
        boolean anyBand = false;

        for (JsonNode scenario : scenarios) {
            String name = scenario.path("name").asText("").toLowerCase(Locale.ROOT);
            BigDecimal probability = decimal(scenario.path("probability"));
            if (probability == null) {
                errors.add("scenario " + name + " has non-numeric value/probability");
                continue;
            }
            if (probability.signum() < 0) {
                errors.add("scenario " + name + " probability must be non-negative");
            }

            boolean hasBandField = hasNonNull(scenario, "low")
                    || hasNonNull(scenario, "mid")
                    || hasNonNull(scenario, "high");
            ScenarioBand band;
            if (hasBandField) {
                anyBand = true;
                BigDecimal low = decimal(scenario.path("low"));
                BigDecimal mid = decimal(scenario.path("mid"));
                BigDecimal high = decimal(scenario.path("high"));
                if (low == null || mid == null || high == null) {
                    errors.add("scenario " + name + " band requires numeric low/mid/high");
                    continue;
                }
                if (low.signum() <= 0 || mid.signum() <= 0 || high.signum() <= 0) {
                    errors.add("scenario " + name + " value must be positive");
                }
                if (low.compareTo(mid) > 0 || mid.compareTo(high) > 0) {
                    errors.add("scenario " + name + " must satisfy low <= mid <= high");
                }
                if (hasNonNull(scenario, "value")) {
                    BigDecimal rawValue = decimal(scenario.path("value"));
                    if (rawValue == null || rawValue.subtract(mid).abs().compareTo(TOLERANCE) > 0) {
                        errors.add("scenario " + name + " value must match mid");
                    }
                }
                band = new ScenarioBand(low, mid, high);
            } else {
                BigDecimal value = decimal(scenario.path("value"));
                if (value == null) {
                    errors.add("scenario " + name + " has non-numeric value/probability");
                    continue;
                }
                if (value.signum() <= 0) {
                    errors.add("scenario " + name + " value must be positive");
                }
                band = new ScenarioBand(value, value, value);
            }

            probabilitySum = probabilitySum.add(probability);
            weightedSum = weightedSum.add(band.mid().multiply(probability).divide(HUNDRED, 6, RoundingMode.HALF_UP));
            switch (name) {
                case "bear" -> bear = band;
                case "base" -> base = band;
                case "bull" -> bull = band;
                default -> errors.add("unknown scenario name: " + name);
            }
        }

        if (bear == null || base == null || bull == null) {
            errors.add("bear/base/bull scenarios are all required");
        } else {
            if (bear.mid().compareTo(base.mid()) > 0 || base.mid().compareTo(bull.mid()) > 0) {
                errors.add("scenario ordering must satisfy bear <= base <= bull");
            } else if (anyBand && (bear.mid().compareTo(base.mid()) >= 0 || base.mid().compareTo(bull.mid()) >= 0)) {
                errors.add("scenario ordering must satisfy bear.mid < base.mid < bull.mid");
            }
            if (anyBand && (bear.high().compareTo(base.mid()) > 0 || base.mid().compareTo(bull.low()) > 0)) {
                errors.add("scenario band boundaries must satisfy bear.high <= base.mid <= bull.low");
            }
        }
        if (probabilitySum.subtract(HUNDRED).abs().compareTo(new BigDecimal("0.01")) > 0) {
            errors.add("scenario probabilities must sum to 100, got " + probabilitySum);
        }

        JsonNode stress = root.path("downside_stress");
        if (stress.isObject() && hasNonNull(stress, "value")) {
            BigDecimal stressValue = decimal(stress.path("value"));
            if (stressValue == null || stressValue.signum() <= 0) {
                errors.add("downside_stress value must be positive");
            } else if (bear != null && stressValue.compareTo(bear.mid()) > 0) {
                errors.add("downside_stress value must be <= bear.mid");
            }
        }

        BigDecimal recomputed = weightedSum.setScale(3, RoundingMode.HALF_UP);
        BigDecimal provided = decimal(root.path("weighted_value"));
        if (provided == null) {
            errors.add("weighted_value missing");
        } else if (provided.subtract(recomputed).abs().compareTo(TOLERANCE) > 0) {
            errors.add("weighted_value mismatch: model=" + provided + " server=" + recomputed);
        }
        if (bear != null && bull != null
                && (recomputed.compareTo(bear.low()) < 0 || recomputed.compareTo(bull.high()) > 0)) {
            errors.add("weighted value outside bear..bull range");
        }

        String uncertainty = root.path("uncertainty").asText("HIGH").toUpperCase(Locale.ROOT);
        if (!List.of("LOW", "MEDIUM", "HIGH").contains(uncertainty)) {
            errors.add("uncertainty must be LOW/MEDIUM/HIGH");
        }

        return new ContractValidationResult(errors.isEmpty(), recomputed, uncertainty, errors);
    }

    private record ScenarioBand(BigDecimal low, BigDecimal mid, BigDecimal high) {
    }

    private boolean hasNonNull(JsonNode node, String field) {
        JsonNode child = node.path(field);
        return !child.isMissingNode() && !child.isNull();
    }

    private void rejectForbiddenKeys(JsonNode node, List<String> errors) {
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> {
                String key = entry.getKey().toLowerCase(Locale.ROOT);
                if (key.contains("buy_price") || key.contains("sell_price")
                        || key.contains("buy_level") || key.contains("sell_level")) {
                    errors.add("model must not output buy/sell price levels: " + entry.getKey());
                }
                rejectForbiddenKeys(entry.getValue(), errors);
            });
        } else if (node.isArray()) {
            node.forEach(child -> rejectForbiddenKeys(child, errors));
        }
    }

    private BigDecimal decimal(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        try {
            return node.isNumber() ? node.decimalValue() : new BigDecimal(node.asText());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
