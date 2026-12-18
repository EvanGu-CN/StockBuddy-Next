package com.stockbuddy.core.portfolio.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.domain.entity.Holding;
import com.stockbuddy.core.domain.entity.HoldingTransaction;
import com.stockbuddy.core.domain.entity.PortfolioCashAccount;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.mapper.HoldingMapper;
import com.stockbuddy.core.domain.mapper.HoldingTransactionMapper;
import com.stockbuddy.core.domain.mapper.PortfolioCashAccountMapper;
import com.stockbuddy.core.portfolio.domain.CashAccountView;
import com.stockbuddy.core.portfolio.domain.CashUpdateRequest;
import com.stockbuddy.core.portfolio.domain.HoldingUpsertRequest;
import com.stockbuddy.core.portfolio.domain.HoldingView;
import com.stockbuddy.core.service.WatchlistService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Holdings and per-currency cash accounts (H-01, design doc §7.8).
 *
 * <p>Hard rules enforced here:
 * <ul>
 *   <li>cash is always per currency — CNY and HKD never merge;</li>
 *   <li>a position is identified by {@code (user_id, market, secid)}, so an A-share and its
 *       H-share listing are independent rows;</li>
 *   <li>currency is derived from market and a mismatching payload is rejected;</li>
 *   <li>negative cash is rejected unless {@code stockbuddy.portfolio.allow-negative-cash}
 *       is switched on;</li>
 *   <li>every read/write is scoped to {@code user_id}; a foreign id answers 404.</li>
 * </ul>
 */
@Service
public class PortfolioService {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final HoldingMapper holdingMapper;
    private final HoldingTransactionMapper transactionMapper;
    private final PortfolioCashAccountMapper cashMapper;
    private final WatchlistService watchlistService;

    @Value("${stockbuddy.portfolio.allow-negative-cash:false}")
    private boolean allowNegativeCash;

    public PortfolioService(HoldingMapper holdingMapper, HoldingTransactionMapper transactionMapper,
                            PortfolioCashAccountMapper cashMapper, WatchlistService watchlistService) {
        this.holdingMapper = holdingMapper;
        this.transactionMapper = transactionMapper;
        this.cashMapper = cashMapper;
        this.watchlistService = watchlistService;
    }

    // -------------------------------------------------------------------- cash

    /** Always returns both currencies, even when no row has been written yet. */
    public List<CashAccountView> cash(Long userId) {
        List<PortfolioCashAccount> rows = cashMapper.selectByUser(userId);
        List<CashAccountView> views = new ArrayList<>(2);
        for (String currency : List.of("CNY", "HKD")) {
            PortfolioCashAccount row = rows.stream()
                    .filter(item -> currency.equals(item.getCurrency()))
                    .findFirst()
                    .orElse(null);
            views.add(row == null
                    ? new CashAccountView(currency, BigDecimal.ZERO.setScale(4), null, false)
                    : new CashAccountView(currency, row.getAvailableCash(), row.getUpdatedAt(), true));
        }
        return views;
    }

    @Transactional
    public CashAccountView saveCash(Long userId, CashUpdateRequest request) {
        String currency = normalizeCurrency(request == null ? null : request.currency());
        BigDecimal amount = signedMoney(request == null ? null : request.availableCash(), "现金余额");
        if (!allowNegativeCash && amount.signum() < 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "现金余额不能为负");
        }
        PortfolioCashAccount existing = cashMapper.selectOne(userId, currency);
        if (existing == null) {
            try {
                cashMapper.insert(userId, currency, amount);
            } catch (DuplicateKeyException ex) {
                cashMapper.updateCash(userId, currency, amount);
            }
        } else {
            cashMapper.updateCash(userId, currency, amount);
        }
        PortfolioCashAccount saved = cashMapper.selectOne(userId, currency);
        return new CashAccountView(currency, saved == null ? amount : saved.getAvailableCash(),
                saved == null ? null : saved.getUpdatedAt(), true);
    }

    // ---------------------------------------------------------------- holdings

    public List<HoldingView> listHoldings(Long userId, boolean includeClosed) {
        List<Holding> rows = holdingMapper.selectList(new LambdaQueryWrapper<Holding>()
                .eq(Holding::getUserId, userId)
                .orderByAsc(Holding::getMarket)
                .orderByAsc(Holding::getSecid));
        List<HoldingView> views = new ArrayList<>(rows.size());
        for (Holding row : rows) {
            if (!includeClosed && row.getQuantity() != null && row.getQuantity().signum() == 0) {
                continue;
            }
            views.add(toView(row));
        }
        return views;
    }

    @Transactional
    public HoldingView createHolding(Long userId, HoldingUpsertRequest request) {
        Normalized normalized = normalize(userId, request);
        if (holdingMapper.selectByNaturalKey(userId, normalized.market(), normalized.secid()) != null) {
            throw new BusinessException(ErrorCode.CONFLICT, "该标的已有持仓，请直接编辑");
        }
        Holding holding = new Holding();
        holding.setUserId(userId);
        apply(holding, normalized);
        try {
            holdingMapper.insert(holding);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "该标的已有持仓，请直接编辑");
        }
        return toView(holding);
    }

    @Transactional
    public HoldingView updateHolding(Long userId, Long id, HoldingUpsertRequest request) {
        Holding holding = findOwnedHolding(userId, id);
        Normalized normalized = normalize(userId, request);
        Holding sameKey = holdingMapper.selectByNaturalKey(userId, normalized.market(), normalized.secid());
        if (sameKey != null && !sameKey.getId().equals(id)) {
            throw new BusinessException(ErrorCode.CONFLICT, "该标的已有持仓，不能重复创建");
        }
        apply(holding, normalized);
        try {
            holdingMapper.updateById(holding);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "该标的已有持仓，不能重复创建");
        }
        return toView(holdingMapper.selectById(id));
    }

    /**
     * Deletes a position together with its transactions. Deleting only the snapshot would
     * orphan the ledger and make a later rebuild resurrect the position.
     */
    @Transactional
    public void deleteHolding(Long userId, Long id) {
        findOwnedHolding(userId, id);
        transactionMapper.delete(new LambdaQueryWrapper<HoldingTransaction>()
                .eq(HoldingTransaction::getUserId, userId)
                .eq(HoldingTransaction::getHoldingId, id));
        holdingMapper.deleteById(id);
    }

    public Holding findOwnedHolding(Long userId, Long id) {
        Holding holding = holdingMapper.selectById(id);
        if (holding == null || !userId.equals(holding.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "持仓不存在");
        }
        return holding;
    }

    // ------------------------------------------------------------------ helpers

    private Normalized normalize(Long userId, HoldingUpsertRequest request) {
        if (request == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "持仓参数不能为空");
        }
        String market = request.market() == null ? null : request.market().trim().toUpperCase(Locale.ROOT);
        String secid = request.secid() == null ? null : request.secid().trim();
        MarketValidator.validate(market, secid);
        String currency = MarketValidator.currencyOf(market);
        if (request.currency() != null && !request.currency().isBlank()
                && !currency.equalsIgnoreCase(request.currency().trim())) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "market 与 currency 不匹配：" + market + " 只能使用 " + currency);
        }
        String name = request.stockName() == null ? "" : request.stockName().trim();
        BigDecimal quantity = money(request.quantity(), "持仓数量");
        BigDecimal averageCost = money(request.averageCost(), "平均成本");
        BigDecimal targetWeight = request.targetWeightPct() == null
                ? null
                : request.targetWeightPct().setScale(2, RoundingMode.HALF_UP);
        if (targetWeight != null
                && (targetWeight.signum() < 0 || targetWeight.compareTo(HUNDRED) > 0)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "目标权重必须在 0 ~ 100 之间");
        }
        Long stockId = request.stockId();
        if (stockId != null) {
            Stock stock = watchlistService.findOwnedStock(userId, stockId);
            if (!market.equals(stock.getMarket()) || !secid.equals(stock.getSecid())) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "stockId 与 market/secid 不一致");
            }
            if (name.isEmpty()) {
                name = stock.getName();
            }
        }
        if (name.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "持仓名称不能为空");
        }
        return new Normalized(stockId, name, market, secid, currency, quantity, averageCost, targetWeight);
    }

    private void apply(Holding holding, Normalized normalized) {
        holding.setStockId(normalized.stockId());
        holding.setStockName(normalized.name());
        holding.setMarket(normalized.market());
        holding.setSecid(normalized.secid());
        holding.setCurrency(normalized.currency());
        holding.setQuantity(normalized.quantity());
        holding.setAverageCost(normalized.averageCost());
        holding.setTargetWeightPct(normalized.targetWeightPct());
    }

    private BigDecimal money(BigDecimal value, String label) {
        if (value == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, label + "不能为空");
        }
        if (value.signum() < 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, label + "不能为负");
        }
        return value.setScale(4, RoundingMode.HALF_UP);
    }

    /** Cash may be negative only when the opt-in switch allows an overdraft. */
    private BigDecimal signedMoney(BigDecimal value, String label) {
        if (value == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, label + "不能为空");
        }
        return value.setScale(4, RoundingMode.HALF_UP);
    }

    private String normalizeCurrency(String raw) {
        String currency = raw == null ? null : raw.trim().toUpperCase(Locale.ROOT);
        if (!"CNY".equals(currency) && !"HKD".equals(currency)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "currency 仅支持 CNY 或 HKD");
        }
        return currency;
    }

    public HoldingView toView(Holding holding) {
        BigDecimal quantity = holding.getQuantity() == null ? BigDecimal.ZERO : holding.getQuantity();
        BigDecimal averageCost = holding.getAverageCost() == null ? BigDecimal.ZERO : holding.getAverageCost();
        BigDecimal costValue = quantity.multiply(averageCost).setScale(4, RoundingMode.HALF_UP);
        return new HoldingView(holding.getId(), holding.getStockId(), holding.getStockName(),
                holding.getMarket(), holding.getSecid(), holding.getCurrency(), quantity, averageCost,
                costValue, holding.getTargetWeightPct(), holding.getCreatedAt(), holding.getUpdatedAt());
    }

    private record Normalized(Long stockId, String name, String market, String secid,
                              String currency, BigDecimal quantity, BigDecimal averageCost,
                              BigDecimal targetWeightPct) {
    }
}
