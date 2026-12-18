package com.stockbuddy.core.domain.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ValuationContractValidatorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ValuationContractValidator validator = new ValuationContractValidator(objectMapper);

    private ObjectNode validTree() throws Exception {
        return (ObjectNode) objectMapper.readTree("""
                {
                  "company": "贵州茅台",
                  "currency": "CNY",
                  "data_as_of": "2025-12-31",
                  "scenarios": [
                    {"name": "bear", "value": 1200, "probability": 25, "rationale": "需求下滑"},
                    {"name": "base", "value": 1500, "probability": 50, "rationale": "稳健"},
                    {"name": "bull", "value": 1800, "probability": 25, "rationale": "提价"}
                  ],
                  "weighted_value": 1500.0,
                  "uncertainty": "MEDIUM",
                  "citations": [{"chunk_uid": "c1"}]
                }
                """);
    }

    private String validJson() throws Exception {
        return validTree().toString();
    }

    @Test
    void recomputesWeightedValueAndAcceptsValidContract() throws Exception {
        ValuationContractValidator.ContractValidationResult result = validator.validate(validJson(), "CNY");

        assertThat(result.valid()).isTrue();
        assertThat(result.weightedValue()).isEqualByComparingTo("1500.000");
        assertThat(result.uncertainty()).isEqualTo("MEDIUM");
    }

    @Test
    void rejectsModelArithmeticMismatch() throws Exception {
        ObjectNode tree = validTree();
        tree.put("weighted_value", 1600.0);

        ValuationContractValidator.ContractValidationResult result = validator.validate(tree.toString(), "CNY");

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(error -> error.contains("weighted_value mismatch"));
    }

    @Test
    void rejectsProbabilitiesThatDoNotSumTo100() throws Exception {
        ObjectNode tree = validTree();
        ((ObjectNode) tree.path("scenarios").get(2)).put("probability", 40);

        ValuationContractValidator.ContractValidationResult result = validator.validate(tree.toString(), "CNY");

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(error -> error.contains("probabilities"));
    }

    @Test
    void rejectsBrokenScenarioOrdering() throws Exception {
        ObjectNode tree = validTree();
        ((ObjectNode) tree.path("scenarios").get(0)).put("value", 1900);

        ValuationContractValidator.ContractValidationResult result = validator.validate(tree.toString(), "CNY");

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(error -> error.contains("ordering"));
    }

    @Test
    void rejectsBuySellPriceLeakage() throws Exception {
        ObjectNode tree = validTree();
        tree.put("buy_price_1", 1200);

        ValuationContractValidator.ContractValidationResult result = validator.validate(tree.toString(), "CNY");

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(error -> error.contains("buy/sell"));
    }

    @Test
    void rejectsCurrencyMismatch() throws Exception {
        ValuationContractValidator.ContractValidationResult result = validator.validate(validJson(), "HKD");

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).anyMatch(error -> error.contains("currency mismatch"));
    }

    @Test
    void rejectsMalformedJson() {
        ValuationContractValidator.ContractValidationResult result = validator.validate("{not-json", "CNY");

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).contains("invalid valuation json");
        assertThat(result.weightedValue()).isNull();
    }

    @Test
    void allErrorsAreCollected() {
        ValuationContractValidator.ContractValidationResult result =
                validator.validate("{\"scenarios\": [], \"currency\": \"HKD\"}", "CNY");

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).contains("scenarios missing");
        assertThat(result.errors()).contains("currency mismatch: expected CNY but was HKD");
        List<String> errors = result.errors();
        assertThat(errors).isNotEmpty();
    }
}
