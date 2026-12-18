package com.stockbuddy.core.portfolio.service;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * XIRR (annualized money-weighted return) for the portfolio ledger (H-02, design doc §7.8).
 *
 * <p>Only the iterative solve uses {@code double} (explicitly allowed by §7.8); the output is
 * rounded to two decimal percentage points and returned as {@code BigDecimal}. The calculator
 * never guesses: fewer than two distinct dates, no negative flow or no positive flow yields
 * {@code null}.
 *
 * <p>Cash flows are the invested/received amounts (BUY negative, SELL/DIVIDEND positive,
 * FEE negative, ADJUSTMENT as recorded) plus the current market value as the terminal
 * positive flow. Idle cash that was never invested is intentionally excluded.
 */
@Component
public class XirrCalculator {

    private static final double DAYS_PER_YEAR = 365.0;
    private static final double LOW_GUESS = -0.9999;
    private static final double HIGH_GUESS = 10.0;
    private static final int MAX_EXPANSIONS = 24;
    private static final int BISECTION_STEPS = 240;

    public BigDecimal compute(List<CashFlow> cashFlows, BigDecimal terminalValue, LocalDate asOf) {
        if (terminalValue == null || asOf == null) {
            return null;
        }
        List<CashFlow> flows = new ArrayList<>();
        if (cashFlows != null) {
            for (CashFlow flow : cashFlows) {
                if (flow != null && flow.amount() != null && flow.amount().signum() != 0) {
                    flows.add(flow);
                }
            }
        }
        if (terminalValue.signum() != 0) {
            flows.add(new CashFlow(asOf, terminalValue));
        }
        if (flows.size() < 2) {
            return null;
        }
        flows.sort(Comparator.comparing(CashFlow::date));
        long distinctDates = flows.stream().map(CashFlow::date).distinct().count();
        if (distinctDates < 2) {
            return null;
        }
        boolean hasNegative = flows.stream().anyMatch(flow -> flow.amount().signum() < 0);
        boolean hasPositive = flows.stream().anyMatch(flow -> flow.amount().signum() > 0);
        if (!hasNegative || !hasPositive) {
            return null;
        }

        LocalDate start = flows.get(0).date();
        double[] years = new double[flows.size()];
        double[] amounts = new double[flows.size()];
        for (int i = 0; i < flows.size(); i++) {
            years[i] = ChronoUnit.DAYS.between(start, flows.get(i).date()) / DAYS_PER_YEAR;
            amounts[i] = flows.get(i).amount().doubleValue();
        }

        double low = LOW_GUESS;
        double high = HIGH_GUESS;
        double fLow = npv(low, years, amounts);
        double fHigh = npv(high, years, amounts);
        int expansions = 0;
        while (sameSign(fLow, fHigh) && expansions < MAX_EXPANSIONS) {
            high *= 2.0;
            fHigh = npv(high, years, amounts);
            expansions++;
        }
        if (sameSign(fLow, fHigh)) {
            // last attempt: push the lower bound closer to -100%
            low = -0.999999;
            fLow = npv(low, years, amounts);
        }
        if (sameSign(fLow, fHigh)) {
            return null;
        }

        double mid = 0.0;
        for (int i = 0; i < BISECTION_STEPS; i++) {
            mid = (low + high) / 2.0;
            double fMid = npv(mid, years, amounts);
            if (Math.abs(fMid) < 1e-10) {
                break;
            }
            if (sameSign(fLow, fMid)) {
                low = mid;
                fLow = fMid;
            } else {
                high = mid;
                fHigh = fMid;
            }
        }
        double ratePct = mid * 100.0;
        if (!Double.isFinite(ratePct)) {
            return null;
        }
        return BigDecimal.valueOf(ratePct).setScale(2, RoundingMode.HALF_UP);
    }

    private double npv(double rate, double[] years, double[] amounts) {
        double base = 1.0 + rate;
        if (base <= 0) {
            return Double.POSITIVE_INFINITY;
        }
        double sum = 0.0;
        for (int i = 0; i < years.length; i++) {
            sum += amounts[i] / Math.pow(base, years[i]);
        }
        return sum;
    }

    private boolean sameSign(double left, double right) {
        return (left >= 0 && right >= 0) || (left <= 0 && right <= 0);
    }

    public record CashFlow(LocalDate date, BigDecimal amount) {
    }
}
