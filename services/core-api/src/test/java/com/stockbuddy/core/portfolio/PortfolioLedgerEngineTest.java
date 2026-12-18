package com.stockbuddy.core.portfolio;

import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.domain.entity.HoldingTransaction;
import com.stockbuddy.core.portfolio.service.PortfolioLedgerEngine;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * H-02 golden cases: weighted moving average, realized PnL, oversell guard and cash effects.
 * Pure engine, no Spring, no database.
 */
class PortfolioLedgerEngineTest {

    private final PortfolioLedgerEngine engine = new PortfolioLedgerEngine();

    @Test
    void buyAddsFeeIntoWeightedAverageCost() {
        PortfolioLedgerEngine.LedgerResult result = engine.replay(List.of(
                tx(1L, "BUY", "2025-01-01", "100", "10", "0", null),
                tx(2L, "BUY", "2025-07-01", "100", "12", "10", null)));

        assertThat(result.quantity()).isEqualByComparingTo("200");
        // (100×10 + 100×12 + 10) / 200 = 11.05
        assertThat(result.averageCost()).isEqualByComparingTo("11.05");
        assertThat(result.cashDelta()).isEqualByComparingTo("-2210");
    }

    @Test
    void sellComputesRealizedPnlAndReleasesCostBasis() {
        PortfolioLedgerEngine.LedgerResult result = engine.replay(List.of(
                tx(1L, "BUY", "2025-01-01", "100", "10", "0", null),
                tx(2L, "BUY", "2025-07-01", "100", "12", "10", null),
                tx(3L, "SELL", "2026-01-01", "50", "15", "5", null)));

        assertThat(result.quantity()).isEqualByComparingTo("150");
        assertThat(result.averageCost()).isEqualByComparingTo("11.05");
        // (15 - 11.05) × 50 - 5 = 192.50
        assertThat(result.realizedPnl()).isEqualByComparingTo("192.50");
        assertThat(result.cashDelta()).isEqualByComparingTo("-1465");
        assertThat(result.sellRealizations()).hasSize(1);
        assertThat(result.sellRealizations().get(0).transactionId()).isEqualTo(3L);
    }

    @Test
    void sellingMoreThanHeldIsRejected() {
        BusinessException error = catchThrowableOfType(() -> engine.replay(List.of(
                        tx(1L, "BUY", "2025-01-01", "100", "10", "0", null),
                        tx(2L, "SELL", "2025-02-01", "101", "11", "0", null))),
                BusinessException.class);
        assertThat(error.getMessage()).contains("卖出数量超过持仓");
    }

    @Test
    void dividendAndFeeOnlyMoveCash() {
        PortfolioLedgerEngine.LedgerResult result = engine.replay(List.of(
                tx(1L, "BUY", "2025-01-01", "100", "10", "0", null),
                tx(2L, "DIVIDEND", "2025-03-01", "0", "0", "0", "100"),
                tx(3L, "FEE", "2025-04-01", "0", "0", "20", null)));

        assertThat(result.quantity()).isEqualByComparingTo("100");
        assertThat(result.averageCost()).isEqualByComparingTo("10");
        // -1000 + 100 - 20
        assertThat(result.cashDelta()).isEqualByComparingTo("-920");
    }

    @Test
    void adjustmentCanCorrectQuantityAndAverageCost() {
        PortfolioLedgerEngine.LedgerResult result = engine.replay(List.of(
                tx(1L, "BUY", "2025-01-01", "100", "10", "0", null),
                tx(2L, "ADJUSTMENT", "2025-02-01", "-20", "0", "0", null),
                tx(3L, "ADJUSTMENT", "2025-03-01", "0", "12", "0", null)));

        assertThat(result.quantity()).isEqualByComparingTo("80");
        assertThat(result.averageCost()).isEqualByComparingTo("12");
    }

    @Test
    void fullSellResetsAverageCostToZero() {
        PortfolioLedgerEngine.LedgerResult result = engine.replay(List.of(
                tx(1L, "BUY", "2025-01-01", "100", "10", "0", null),
                tx(2L, "SELL", "2025-02-01", "100", "11", "0", null)));

        assertThat(result.quantity()).isZero();
        assertThat(result.averageCost()).isZero();
        assertThat(result.realizedPnl()).isEqualByComparingTo("100");
    }

    @Test
    void emptyLedgerIsANoOp() {
        PortfolioLedgerEngine.LedgerResult result = engine.replay(List.of());
        assertThat(result.quantity()).isZero();
        assertThat(result.averageCost()).isZero();
        assertThat(result.cashDelta()).isZero();
        assertThat(result.sellRealizations()).isEmpty();
    }

    private HoldingTransaction tx(Long id, String type, String date, String qty, String price,
                                  String fee, String cashAmount) {
        HoldingTransaction tx = new HoldingTransaction();
        tx.setId(id);
        tx.setTxType(type);
        tx.setTradeDate(LocalDate.parse(date));
        tx.setQuantity(new BigDecimal(qty));
        tx.setPrice(new BigDecimal(price));
        tx.setFee(new BigDecimal(fee));
        tx.setCashAmount(cashAmount == null ? null : new BigDecimal(cashAmount));
        return tx;
    }
}
