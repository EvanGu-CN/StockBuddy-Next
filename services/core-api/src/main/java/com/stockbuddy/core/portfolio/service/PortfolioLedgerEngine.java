package com.stockbuddy.core.portfolio.service;

import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.domain.entity.HoldingTransaction;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic replay of the holding ledger (design doc §7.8, H-02).
 *
 * <p>{@code holding_transactions} is the only source of truth. This engine replays rows in
 * {@code (trade_date, id)} order with a weighted moving average cost:
 *
 * <ul>
 *   <li>{@code OPENING / BUY}: quantity increases, total cost increases by
 *       {@code qty × price + fee}, average cost is recomputed;</li>
 *   <li>{@code SELL}: quantity decreases, the cost basis is released at the current average,
 *       and realized PnL is {@code (price - avgCost) × qty - fee}; overselling is rejected;</li>
 *   <li>{@code DIVIDEND / FEE / ADJUSTMENT}: no automatic quantity change except an explicit
 *       signed adjustment quantity; cash effects are returned separately so the caller can
 *       apply them to the per-currency cash account.</li>
 * </ul>
 *
 * <p>All money math is {@link BigDecimal}; the engine is pure and never touches the clock,
 * database or Redis.
 */
@Component
public class PortfolioLedgerEngine {

    public static final String OPENING = "OPENING";
    public static final String BUY = "BUY";
    public static final String SELL = "SELL";
    public static final String DIVIDEND = "DIVIDEND";
    public static final String FEE = "FEE";
    public static final String ADJUSTMENT = "ADJUSTMENT";

    private static final List<String> TYPES =
            List.of(OPENING, BUY, SELL, DIVIDEND, FEE, ADJUSTMENT);
    private static final int MONEY_SCALE = 4;
    private static final int CALC_SCALE = 10;

    public static List<String> supportedTypes() {
        return TYPES;
    }

    /**
     * Replays one holding's transactions. An empty list is a valid no-op; the caller decides
     * whether a manually entered snapshot should be left untouched.
     */
    public LedgerResult replay(List<HoldingTransaction> transactions) {
        BigDecimal quantity = BigDecimal.ZERO;
        BigDecimal totalCost = BigDecimal.ZERO;
        BigDecimal averageCost = BigDecimal.ZERO;
        BigDecimal realizedPnl = BigDecimal.ZERO;
        BigDecimal cashDelta = BigDecimal.ZERO;
        List<SellRealization> sellRealizations = new ArrayList<>();

        if (transactions == null) {
            return new LedgerResult(scale(quantity), scale(averageCost), scale(realizedPnl),
                    scale(cashDelta), sellRealizations);
        }
        for (HoldingTransaction tx : transactions) {
            String type = tx.getTxType() == null ? "" : tx.getTxType().trim().toUpperCase();
            if (!TYPES.contains(type)) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "未知流水类型: " + tx.getTxType());
            }
            BigDecimal txQty = nz(tx.getQuantity());
            BigDecimal price = nz(tx.getPrice());
            BigDecimal fee = nz(tx.getFee());
            switch (type) {
                case OPENING, BUY -> {
                    if (txQty.signum() <= 0) {
                        throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                                type + " 的数量必须大于 0");
                    }
                    totalCost = totalCost.add(txQty.multiply(price)).add(fee);
                    quantity = quantity.add(txQty);
                    averageCost = divide(totalCost, quantity);
                    cashDelta = cashDelta.add(cashEffect(tx));
                }
                case SELL -> {
                    if (txQty.signum() <= 0) {
                        throw new BusinessException(ErrorCode.VALIDATION_ERROR, "卖出数量必须大于 0");
                    }
                    if (txQty.compareTo(quantity) > 0) {
                        throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                                "卖出数量超过持仓：" + txQty.stripTrailingZeros().toPlainString()
                                        + " > " + quantity.stripTrailingZeros().toPlainString());
                    }
                    BigDecimal pnl = price.subtract(averageCost).multiply(txQty).subtract(fee)
                            .setScale(MONEY_SCALE, RoundingMode.HALF_UP);
                    realizedPnl = realizedPnl.add(pnl);
                    sellRealizations.add(new SellRealization(tx.getId(), pnl));
                    totalCost = totalCost.subtract(averageCost.multiply(txQty)
                            .setScale(CALC_SCALE, RoundingMode.HALF_UP));
                    quantity = quantity.subtract(txQty);
                    if (quantity.signum() == 0) {
                        totalCost = BigDecimal.ZERO;
                        averageCost = BigDecimal.ZERO;
                    } else {
                        averageCost = divide(totalCost, quantity);
                    }
                    cashDelta = cashDelta.add(cashEffect(tx));
                }
                case DIVIDEND -> cashDelta = cashDelta.add(cashEffect(tx));
                case FEE -> cashDelta = cashDelta.add(cashEffect(tx));
                case ADJUSTMENT -> {
                    BigDecimal delta = txQty;
                    BigDecimal next = quantity.add(delta);
                    if (next.signum() < 0) {
                        throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                                "调整后持仓数量不能为负");
                    }
                    if (delta.signum() != 0 || (price.signum() > 0 && next.signum() > 0)) {
                        if (price.signum() > 0 && next.signum() > 0) {
                            averageCost = price.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
                            totalCost = next.multiply(averageCost);
                        } else {
                            totalCost = totalCost.add(delta.multiply(averageCost));
                        }
                        quantity = next;
                        if (quantity.signum() == 0) {
                            totalCost = BigDecimal.ZERO;
                            averageCost = BigDecimal.ZERO;
                        }
                    }
                    cashDelta = cashDelta.add(cashEffect(tx));
                }
                default -> throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "未知流水类型: " + type);
            }
        }
        return new LedgerResult(scale(quantity), scale(averageCost), scale(realizedPnl),
                scale(cashDelta), sellRealizations);
    }

    /**
     * Cash effect of a single transaction on its currency account. The sign convention is
     * "positive = cash increases". OPENING never moves cash: it only establishes a position.
     */
    public BigDecimal cashEffect(HoldingTransaction tx) {
        if (tx == null) {
            return BigDecimal.ZERO.setScale(MONEY_SCALE);
        }
        String type = tx.getTxType() == null ? "" : tx.getTxType().trim().toUpperCase();
        BigDecimal qty = nz(tx.getQuantity());
        BigDecimal price = nz(tx.getPrice());
        BigDecimal fee = nz(tx.getFee());
        BigDecimal cashAmount = tx.getCashAmount();
        return switch (type) {
            case OPENING -> BigDecimal.ZERO.setScale(MONEY_SCALE);
            case BUY -> qty.multiply(price).add(fee).negate().setScale(MONEY_SCALE, RoundingMode.HALF_UP);
            case SELL -> qty.multiply(price).subtract(fee).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
            case DIVIDEND -> (cashAmount != null ? cashAmount : qty.multiply(price))
                    .setScale(MONEY_SCALE, RoundingMode.HALF_UP);
            case FEE -> (cashAmount != null ? cashAmount : fee).negate()
                    .setScale(MONEY_SCALE, RoundingMode.HALF_UP);
            case ADJUSTMENT -> (cashAmount == null ? BigDecimal.ZERO : cashAmount)
                    .setScale(MONEY_SCALE, RoundingMode.HALF_UP);
            default -> BigDecimal.ZERO.setScale(MONEY_SCALE);
        };
    }

    private BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private BigDecimal divide(BigDecimal total, BigDecimal quantity) {
        if (quantity.signum() == 0) {
            return BigDecimal.ZERO.setScale(MONEY_SCALE);
        }
        return total.divide(quantity, CALC_SCALE, RoundingMode.HALF_UP)
                .setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }

    private BigDecimal scale(BigDecimal value) {
        return value.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }

    public record SellRealization(Long transactionId, BigDecimal realizedPnl) {
    }

    public record LedgerResult(BigDecimal quantity,
                               BigDecimal averageCost,
                               BigDecimal realizedPnl,
                               BigDecimal cashDelta,
                               List<SellRealization> sellRealizations) {

        public LedgerResult {
            sellRealizations = sellRealizations == null ? List.of() : List.copyOf(sellRealizations);
        }
    }
}
