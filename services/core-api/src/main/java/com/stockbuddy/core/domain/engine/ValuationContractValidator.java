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
        BigDecimal bear = null;
        BigDecimal base = null;
        BigDecimal bull = null;

        for (JsonNode scenario : scenarios) {
            String name = scenario.path("name").asText("").toLowerCase(Locale.ROOT);
            BigDecimal value = decimal(scenario.path("value"));
            BigDecimal probability = decimal(scenario.path("probability"));
            if (value == null || probability == null) {
                errors.add("scenario " + name + " has non-numeric value/probability");
                continue;
            }
            if (value.signum() <= 0) {
                errors.add("scenario " + name + " value must be positive");
            }
            if (probability.signum() < 0) {
                errors.add("scenario " + name + " probability must be non-negative");
            }
            probabilitySum = probabilitySum.add(probability);
            weightedSum = weightedSum.add(value.multiply(probability).divide(HUNDRED, 6, RoundingMode.HALF_UP));
            switch (name) {
                case "bear" -> bear = value;
                case "base" -> base = value;
                case "bull" -> bull = value;
                default -> errors.add("unknown scenario name: " + name);
            }
        }

        if (bear == null || base == null || bull == null) {
            errors.add("bear/base/bull scenarios are all required");
        } else if (bear.compareTo(base) > 0 || base.compareTo(bull) > 0) {
            errors.add("scenario ordering must satisfy bear <= base <= bull");
        }
        if (probabilitySum.subtract(HUNDRED).abs().compareTo(new BigDecimal("0.01")) > 0) {
            errors.add("scenario probabilities must sum to 100, got " + probabilitySum);
        }

        BigDecimal recomputed = weightedSum.setScale(3, RoundingMode.HALF_UP);
        BigDecimal provided = decimal(root.path("weighted_value"));
        if (provided == null) {
            errors.add("weighted_value missing");
        } else if (provided.subtract(recomputed).abs().compareTo(TOLERANCE) > 0) {
            errors.add("weighted_value mismatch: model=" + provided + " server=" + recomputed);
        }
        if (bear != null && bull != null
                && (recomputed.compareTo(bear) < 0 || recomputed.compareTo(bull) > 0)) {
            errors.add("weighted value outside bear..bull range");
        }

        String uncertainty = root.path("uncertainty").asText("HIGH").toUpperCase(Locale.ROOT);
        if (!List.of("LOW", "MEDIUM", "HIGH").contains(uncertainty)) {
            errors.add("uncertainty must be LOW/MEDIUM/HIGH");
        }

        return new ContractValidationResult(errors.isEmpty(), recomputed, uncertainty, errors);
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
