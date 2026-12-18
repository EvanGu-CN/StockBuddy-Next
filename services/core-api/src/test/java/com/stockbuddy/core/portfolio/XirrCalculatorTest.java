package com.stockbuddy.core.portfolio;

import com.stockbuddy.core.portfolio.service.XirrCalculator;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * H-02 XIRR golden cases. The multi-flow case was computed independently (bisection, ACT/365)
 * before being frozen here.
 */
class XirrCalculatorTest {

    private final XirrCalculator calculator = new XirrCalculator();

    @Test
    void oneYearTenPercent() {
        BigDecimal result = calculator.compute(
                List.of(flow("2025-01-01", "-1000")), new BigDecimal("1100"),
                LocalDate.parse("2026-01-01"));
        assertThat(result).isEqualByComparingTo("10.00");
    }

    @Test
    void negativeReturnIsReportedAsNegative() {
        BigDecimal result = calculator.compute(
                List.of(flow("2025-01-01", "-1000")), new BigDecimal("900"),
                LocalDate.parse("2026-01-01"));
        assertThat(result).isEqualByComparingTo("-10.00");
    }

    @Test
    void multiFlowGoldenMatchesIndependentBisection() {
        List<XirrCalculator.CashFlow> flows = List.of(
                flow("2025-01-01", "-1000"),
                flow("2025-07-01", "-1210"),
                flow("2025-10-01", "100"),
                flow("2026-01-01", "745"));
        BigDecimal result = calculator.compute(flows, new BigDecimal("2100"),
                LocalDate.parse("2026-03-01"));
        assertThat(result).isEqualByComparingTo("40.52");
    }

    @Test
    void missingTerminalOrSingleSidedFlowsReturnNull() {
        assertThat(calculator.compute(List.of(flow("2025-01-01", "-1000")), null,
                LocalDate.parse("2026-01-01"))).isNull();
        assertThat(calculator.compute(List.of(flow("2025-01-01", "-1000")), BigDecimal.ZERO,
                LocalDate.parse("2026-01-01"))).isNull();
        assertThat(calculator.compute(List.of(), new BigDecimal("1100"),
                LocalDate.parse("2026-01-01"))).isNull();
    }

    @Test
    void flowsOnASingleDateReturnNull() {
        BigDecimal result = calculator.compute(
                List.of(flow("2025-01-01", "-1000")), new BigDecimal("1100"),
                LocalDate.parse("2025-01-01"));
        assertThat(result).isNull();
    }

    private XirrCalculator.CashFlow flow(String date, String amount) {
        return new XirrCalculator.CashFlow(LocalDate.parse(date), new BigDecimal(amount));
    }
}
