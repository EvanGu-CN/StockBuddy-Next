package com.stockbuddy.core.domain.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-05 golden matrix for the rewritten §7.3 ladder.
 *
 * <p>Inputs and expectations live in {@code golden/reference_ladder_cases.json} (written from
 * the design rules, not copied from the legacy test file). Every derivable case is checked on
 * the geometric anchors, the clamped step range, strict monotonicity and exact exchange-tick
 * alignment; rejection cases must name the same reject code as the design.
 */
class ReferenceLadderEngineTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ReferenceLadderEngine engine = new ReferenceLadderEngine();

    static Stream<JsonNode> cases() throws Exception {
        try (InputStream in = ReferenceLadderEngineTest.class.getResourceAsStream(
                "/golden/reference_ladder_cases.json")) {
            assertThat(in).as("golden fixture must exist").isNotNull();
            JsonNode root = MAPPER.readTree(in);
            List<JsonNode> list = new ArrayList<>();
            root.forEach(list::add);
            return list.stream();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void goldenCase(JsonNode testCase) {
        String name = testCase.path("name").asText();
        ReferenceLadderEngine.LadderResult result = engine.derive(request(testCase));
        JsonNode expect = testCase.path("expect");

        boolean derivable = expect.path("derivable").asBoolean();
        assertThat(result.derivable()).as(name).isEqualTo(derivable);
        if (!derivable) {
            assertThat(result.rejectCode()).as(name).isEqualTo(expect.path("rejectCode").asText());
            assertThat(result.reasons()).as(name).isNotEmpty();
            assertThat(result.buy()).isEmpty();
            assertThat(result.sell()).isEmpty();
            return;
        }

        assertThat(result.rejectCode()).as(name).isNull();
        if (expect.hasNonNull("buyAnchor")) {
            assertThat(result.buyAnchor()).as(name)
                    .isEqualByComparingTo(new BigDecimal(expect.path("buyAnchor").asText()));
        }
        if (expect.hasNonNull("sellAnchor")) {
            assertThat(result.sellAnchor()).as(name)
                    .isEqualByComparingTo(new BigDecimal(expect.path("sellAnchor").asText()));
        }
        if (expect.hasNonNull("buyStepPct")) {
            assertThat(result.buyStepPct()).as(name)
                    .isEqualByComparingTo(new BigDecimal(expect.path("buyStepPct").asText()));
        }
        if (expect.hasNonNull("sellStepPct")) {
            assertThat(result.sellStepPct()).as(name)
                    .isEqualByComparingTo(new BigDecimal(expect.path("sellStepPct").asText()));
        }
        if (expect.has("pricePosition")) {
            assertThat(result.pricePosition()).as(name)
                    .isEqualTo(expect.path("pricePosition").isNull() ? null
                            : expect.path("pricePosition").asText());
        }
        if (expect.has("buy")) {
            assertThat(result.buyPrices()).as(name).containsExactlyElementsOf(decimals(expect.path("buy")));
        }
        if (expect.has("sell")) {
            assertThat(result.sellPrices()).as(name).containsExactlyElementsOf(decimals(expect.path("sell")));
        }

        String market = testCase.path("market").asText();
        assertStrictlyOrdered(result, name);
        assertTickAligned(result, market, name);
        assertStepsWithinDesignRange(result, name);
        assertThat(result.buy()).as(name).hasSize(testCase.path("buyCount").asInt());
        assertThat(result.sell()).as(name).hasSize(testCase.path("sellCount").asInt());
        assertThat(result.notes()).as(name).isNotEmpty();
    }

    @Test
    void everyTierCarriesItsOwnBasisText() {
        JsonNode testCase;
        try {
            testCase = cases().findFirst().orElseThrow();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        ReferenceLadderEngine.LadderResult result = engine.derive(request(testCase));

        assertThat(result.buy()).allSatisfy(tier -> assertThat(tier.basis()).isNotBlank());
        assertThat(result.buy().get(0).basis()).contains("买入锚点");
        assertThat(result.buy().get(1).basis()).contains("下移");
        assertThat(result.sell().get(1).basis()).contains("上移");
        assertThat(result.buy().get(0).tier()).isEqualTo(1);
    }

    @Test
    void nthRootIsAccurateEnoughForTheGeometricStep() {
        assertThat(ReferenceLadderEngine.nthRoot(new BigDecimal("80"), 4))
                .isCloseTo(new BigDecimal("2.9906975624"), org.assertj.core.data.Offset.offset(new BigDecimal("1E-9")));
        assertThat(ReferenceLadderEngine.nthRoot(new BigDecimal("100"), 2))
                .isCloseTo(BigDecimal.TEN, org.assertj.core.data.Offset.offset(new BigDecimal("1E-9")));
    }

    @Test
    void tickTableMatchesTheExchangeRules() {
        assertThat(ReferenceLadderEngine.tickSize("A_SHARE", new BigDecimal("100"))).isEqualByComparingTo("0.01");
        assertThat(ReferenceLadderEngine.tickSize("HK_STOCK", new BigDecimal("0.249"))).isEqualByComparingTo("0.001");
        assertThat(ReferenceLadderEngine.tickSize("HK_STOCK", new BigDecimal("0.25"))).isEqualByComparingTo("0.005");
        assertThat(ReferenceLadderEngine.tickSize("HK_STOCK", new BigDecimal("19.99"))).isEqualByComparingTo("0.02");
        assertThat(ReferenceLadderEngine.tickSize("HK_STOCK", new BigDecimal("20.00"))).isEqualByComparingTo("0.05");
        assertThat(ReferenceLadderEngine.tickSize("HK_STOCK", new BigDecimal("1999.99"))).isEqualByComparingTo("1");
        assertThat(ReferenceLadderEngine.tickSize("HK_STOCK", new BigDecimal("2000.00"))).isEqualByComparingTo("2");
        assertThat(ReferenceLadderEngine.tickSize("HK_STOCK", new BigDecimal("5000.00"))).isEqualByComparingTo("5");
    }

    @Test
    void scenarioJsonReaderSupportsTopLevelArrayFromValuationStorage() {
        ScenarioJsonReader reader = new ScenarioJsonReader(MAPPER);
        String topLevelArrayJson = """
                [
                  {"name": "bear", "value": 38, "probability": 25, "rationale": "弱复苏"},
                  {"name": "base", "value": 46, "probability": 50, "rationale": "稳健"},
                  {"name": "bull", "value": 54, "probability": 25, "rationale": "景气"}
                ]
                """;
        ScenarioJsonReader.Scenarios topLevel = reader.read(topLevelArrayJson);
        assertThat(topLevel.bear()).isEqualTo(ReferenceLadderEngine.Scenario.point(new BigDecimal("38")));
        assertThat(topLevel.base()).isEqualTo(ReferenceLadderEngine.Scenario.point(new BigDecimal("46")));
        assertThat(topLevel.bull()).isEqualTo(ReferenceLadderEngine.Scenario.point(new BigDecimal("54")));

        LocalDate today = LocalDate.now();
        ReferenceLadderEngine.LadderResult result = engine.derive(new ReferenceLadderEngine.LadderRequest(
                "A_SHARE", "CNY", new BigDecimal("46.000"), "MEDIUM",
                topLevel.bear(), topLevel.base(), topLevel.bull(),
                today, today, new BigDecimal("42.78"), 4, 3, LadderSettings.DEFAULT));
        assertThat(result.derivable()).isTrue();
        assertThat(result.buyPrices()).hasSize(4);
        assertThat(result.sellPrices()).hasSize(3);

        String wrappedJson = "{\"scenarios\":" + topLevelArrayJson + "}";
        assertThat(reader.read(wrappedJson)).isEqualTo(topLevel);
    }

    // ------------------------------------------------------------------ assertions

    private void assertStrictlyOrdered(ReferenceLadderEngine.LadderResult result, String name) {
        List<BigDecimal> buy = result.buyPrices();
        List<BigDecimal> sell = result.sellPrices();
        for (int i = 1; i < buy.size(); i++) {
            assertThat(buy.get(i - 1)).as(name + " buy must strictly decrease").isGreaterThan(buy.get(i));
        }
        for (int i = 1; i < sell.size(); i++) {
            assertThat(sell.get(i - 1)).as(name + " sell must strictly increase").isLessThan(sell.get(i));
        }
        assertThat(buy.get(0)).as(name + " buy1 must stay below sell1").isLessThan(sell.get(0));
        assertThat(buy).as(name + " prices must stay positive").allMatch(price -> price.signum() > 0);
    }

    private void assertTickAligned(ReferenceLadderEngine.LadderResult result, String market, String name) {
        for (BigDecimal price : result.buyPrices()) {
            BigDecimal tick = ReferenceLadderEngine.tickSize(market, price);
            assertThat(price.remainder(tick)).as(name + " buy " + price + " off the " + tick + " grid")
                    .isEqualByComparingTo(BigDecimal.ZERO);
        }
        for (BigDecimal price : result.sellPrices()) {
            BigDecimal tick = ReferenceLadderEngine.tickSize(market, price);
            assertThat(price.remainder(tick)).as(name + " sell " + price + " off the " + tick + " grid")
                    .isEqualByComparingTo(BigDecimal.ZERO);
        }
    }

    private void assertStepsWithinDesignRange(ReferenceLadderEngine.LadderResult result, String name) {
        assertThat(result.buyStepPct()).as(name).isBetween(new BigDecimal("6"), new BigDecimal("10"));
        assertThat(result.sellStepPct()).as(name).isBetween(new BigDecimal("8"), new BigDecimal("15"));
    }

    // ------------------------------------------------------------------ fixture mapping

    private ReferenceLadderEngine.LadderRequest request(JsonNode node) {
        LadderSettings settings = LadderSettings.DEFAULT
                .withAllowHighUncertainty(node.path("allowHighUncertainty").asBoolean(true));
        Integer daysAgo = node.path("dataAsOfDaysAgo").isNull() ? null : node.path("dataAsOfDaysAgo").asInt();
        LocalDate today = LocalDate.now();
        return new ReferenceLadderEngine.LadderRequest(
                text(node, "market"),
                text(node, "currency"),
                decimal(node, "weighted"),
                text(node, "uncertainty"),
                scenario(node.path("bear")),
                scenario(node.path("base")),
                scenario(node.path("bull")),
                daysAgo == null ? null : today.minusDays(daysAgo),
                today,
                decimal(node, "currentPrice"),
                node.path("buyCount").asInt(5),
                node.path("sellCount").asInt(5),
                settings);
    }

    private ReferenceLadderEngine.Scenario scenario(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        return new ReferenceLadderEngine.Scenario(
                decimal(node, "low"), decimal(node, "mid"), decimal(node, "high"));
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNull() || value.isMissingNode() ? null : value.asText();
    }

    private BigDecimal decimal(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isNull() || value.isMissingNode()) {
            return null;
        }
        return new BigDecimal(value.asText());
    }

    private List<BigDecimal> decimals(JsonNode array) {
        List<BigDecimal> values = new ArrayList<>();
        array.forEach(item -> values.add(new BigDecimal(item.asText())));
        return values;
    }
}
