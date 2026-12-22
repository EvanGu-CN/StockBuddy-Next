package com.stockbuddy.core.portfolio.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.company.domain.FxRate;
import com.stockbuddy.core.company.service.FxService;
import com.stockbuddy.core.domain.entity.Holding;
import com.stockbuddy.core.domain.entity.HoldingTransaction;
import com.stockbuddy.core.domain.entity.PortfolioCashAccount;
import com.stockbuddy.core.domain.mapper.HoldingMapper;
import com.stockbuddy.core.domain.mapper.HoldingTransactionMapper;
import com.stockbuddy.core.domain.mapper.PortfolioCashAccountMapper;
import com.stockbuddy.core.portfolio.domain.CurrencySummaryView;
import com.stockbuddy.core.portfolio.domain.HoldingView;
import com.stockbuddy.core.portfolio.domain.PortfolioSummaryView;
import com.stockbuddy.core.portfolio.domain.TransactionRequest;
import com.stockbuddy.core.portfolio.domain.TransactionView;
import com.stockbuddy.core.quote.domain.QuoteBatch;
import com.stockbuddy.core.quote.domain.QuoteSnapshot;
import com.stockbuddy.core.quote.domain.QuoteTarget;
import com.stockbuddy.core.quote.service.QuoteService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Orchestrates the holding ledger (H-02): transaction entry, idempotent replay, cash linkage
 * and the per-currency summary with XIRR.
 *
 * <p>Cash is locked with {@code SELECT ... FOR UPDATE} before any ledger write, so two
 * concurrent buys can never overwrite each other's balance. A replay never changes cash:
 * only the inserted/deleted transaction's cash effect is applied, which keeps
 * {@code POST /holdings/rebuild} idempotent.
 */
@Service
public class PortfolioLedgerService {

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(4);
    private static final int QUOTE_CHUNK = 50;
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final HoldingMapper holdingMapper;
    private final HoldingTransactionMapper transactionMapper;
    private final PortfolioCashAccountMapper cashMapper;
    private final PortfolioService portfolioService;
    private final PortfolioLedgerEngine ledgerEngine;
    private final XirrCalculator xirrCalculator;
    private final QuoteService quoteService;
    @Nullable
    private final FxService fxService;

    @Value("${stockbuddy.portfolio.allow-negative-cash:false}")
    private boolean allowNegativeCash;

    public PortfolioLedgerService(HoldingMapper holdingMapper, HoldingTransactionMapper transactionMapper,
                                  PortfolioCashAccountMapper cashMapper, PortfolioService portfolioService,
                                  PortfolioLedgerEngine ledgerEngine, XirrCalculator xirrCalculator,
                                  QuoteService quoteService) {
        this(holdingMapper, transactionMapper, cashMapper, portfolioService, ledgerEngine,
                xirrCalculator, quoteService, null);
    }

    @Autowired
    public PortfolioLedgerService(HoldingMapper holdingMapper, HoldingTransactionMapper transactionMapper,
                                  PortfolioCashAccountMapper cashMapper, PortfolioService portfolioService,
                                  PortfolioLedgerEngine ledgerEngine, XirrCalculator xirrCalculator,
                                  QuoteService quoteService, @Nullable FxService fxService) {
        this.holdingMapper = holdingMapper;
        this.transactionMapper = transactionMapper;
        this.cashMapper = cashMapper;
        this.portfolioService = portfolioService;
        this.ledgerEngine = ledgerEngine;
        this.xirrCalculator = xirrCalculator;
        this.quoteService = quoteService;
        this.fxService = fxService;
    }

    public List<TransactionView> listTransactions(Long userId, Long holdingId) {
        List<HoldingTransaction> rows;
        if (holdingId != null) {
            portfolioService.findOwnedHolding(userId, holdingId);
            rows = transactionMapper.selectByHoldingOrdered(userId, holdingId);
            rows = new ArrayList<>(rows);
            rows.sort(Comparator.comparing(HoldingTransaction::getTradeDate)
                    .thenComparing(HoldingTransaction::getId).reversed());
        } else {
            rows = transactionMapper.selectByUserNewestFirst(userId);
        }
        return rows.stream().map(this::toView).toList();
    }

    @Transactional
    public TransactionView createTransaction(Long userId, TransactionRequest request) {
        Holding holding = resolveHolding(userId, request);
        Holding locked = holdingMapper.selectForUpdate(holding.getId());
        if (locked == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "持仓不存在");
        }
        HoldingTransaction entity = buildEntity(locked, request);
        PortfolioCashAccount cash = ensureCashForUpdate(userId, locked.getCurrency());
        BigDecimal effect = ledgerEngine.cashEffect(entity);
        BigDecimal nextCash = cash.getAvailableCash().add(effect);
        if (!allowNegativeCash && nextCash.signum() < 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "现金不足：本次流水需要 " + effect.negate().stripTrailingZeros().toPlainString()
                            + "，当前可用 " + cash.getAvailableCash().stripTrailingZeros().toPlainString()
                            + "；请先补录现金账户");
        }
        transactionMapper.insert(entity);
        rebuildOne(userId, locked);
        cashMapper.updateCash(userId, locked.getCurrency(), nextCash.setScale(4, RoundingMode.HALF_UP));
        return toView(entity);
    }

    @Transactional
    public TransactionView updateTransaction(Long userId, Long id, TransactionRequest request) {
        HoldingTransaction existing = transactionMapper.selectForUpdate(id);
        if (existing == null || !userId.equals(existing.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "流水不存在");
        }
        Holding holding = holdingMapper.selectForUpdate(existing.getHoldingId());
        if (holding == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "持仓不存在");
        }
        HoldingTransaction updated = buildEntity(holding, request);
        updated.setId(existing.getId());
        updated.setCreatedAt(existing.getCreatedAt());

        PortfolioCashAccount cash = ensureCashForUpdate(userId, existing.getCurrency());
        BigDecimal oldEffect = ledgerEngine.cashEffect(existing);
        BigDecimal newEffect = ledgerEngine.cashEffect(updated);
        BigDecimal nextCash = cash.getAvailableCash().subtract(oldEffect).add(newEffect);
        if (!allowNegativeCash && nextCash.signum() < 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "修改该流水会导致现金为负，请先补录现金或调整金额");
        }
        transactionMapper.updateById(updated);
        rebuildOne(userId, holding);
        cashMapper.updateCash(userId, existing.getCurrency(), nextCash.setScale(4, RoundingMode.HALF_UP));
        return toView(updated);
    }

    @Transactional
    public void deleteTransaction(Long userId, Long id) {
        HoldingTransaction tx = transactionMapper.selectForUpdate(id);
        if (tx == null || !userId.equals(tx.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "流水不存在");
        }
        Holding holding = holdingMapper.selectForUpdate(tx.getHoldingId());
        if (holding == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "持仓不存在");
        }
        PortfolioCashAccount cash = ensureCashForUpdate(userId, tx.getCurrency());
        BigDecimal reverse = ledgerEngine.cashEffect(tx).negate();
        BigDecimal nextCash = cash.getAvailableCash().add(reverse);
        if (!allowNegativeCash && nextCash.signum() < 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "删除该流水会导致现金为负，请先补录现金");
        }
        transactionMapper.deleteById(id);
        rebuildOne(userId, holding);
        cashMapper.updateCash(userId, tx.getCurrency(), nextCash.setScale(4, RoundingMode.HALF_UP));
    }

    /**
     * Replays every holding of the caller from its transactions. Idempotent: the snapshot is
     * rebuilt from zero each time and cash is intentionally left untouched.
     */
    @Transactional
    public List<HoldingView> rebuild(Long userId) {
        List<Holding> holdings = holdingMapper.selectList(new LambdaQueryWrapper<Holding>()
                .eq(Holding::getUserId, userId)
                .orderByAsc(Holding::getId));
        for (Holding holding : holdings) {
            rebuildOne(userId, holding);
        }
        return holdings.stream().map(portfolioService::toView).toList();
    }

    public PortfolioSummaryView summary(Long userId) {
        LocalDate today = LocalDate.now(ZONE);
        List<HoldingView> holdings = portfolioService.listHoldings(userId, false);
        PriceSnapshot priceSnapshot = latestPrices(holdings);
        Map<String, BigDecimal> prices = priceSnapshot.prices();
        List<HoldingTransaction> transactions = transactionMapper.selectByUserOrdered(userId);

        List<CurrencySummaryView> currencies = new ArrayList<>(2);
        for (String currency : List.of("CNY", "HKD")) {
            BigDecimal cash = cashOf(userId, currency);
            List<HoldingView> currencyHoldings = holdings.stream()
                    .filter(holding -> currency.equals(holding.currency()))
                    .toList();
            boolean quoteMissing = currencyHoldings.stream()
                    .anyMatch(holding -> !prices.containsKey(key(holding.market(), holding.secid())));

            BigDecimal costValue = ZERO;
            BigDecimal marketValue = BigDecimal.ZERO.setScale(4);
            for (HoldingView holding : currencyHoldings) {
                costValue = costValue.add(holding.costValue());
                marketValue = marketValue.add(holding.quantity()
                        .multiply(prices.getOrDefault(key(holding.market(), holding.secid()), BigDecimal.ZERO)));
            }
            costValue = costValue.setScale(4, RoundingMode.HALF_UP);
            if (quoteMissing) {
                marketValue = null;
            } else {
                marketValue = marketValue.setScale(4, RoundingMode.HALF_UP);
            }

            BigDecimal realized = transactions.stream()
                    .filter(tx -> currency.equals(tx.getCurrency()))
                    .map(tx -> tx.getRealizedPnl() == null ? BigDecimal.ZERO : tx.getRealizedPnl())
                    .reduce(BigDecimal.ZERO, BigDecimal::add)
                    .setScale(4, RoundingMode.HALF_UP);

            BigDecimal unrealized = marketValue == null ? null : marketValue.subtract(costValue);
            BigDecimal totalAssets = marketValue == null ? null : cash.add(marketValue);
            String xirr = marketValue == null ? null : computeXirr(transactions, currency, marketValue, today);
            currencies.add(new CurrencySummaryView(currency, cash, marketValue, costValue,
                    unrealized, realized, totalAssets, xirr, quoteMissing));
        }

        String fxNote = "分币种独立展示，不做汇率折算；A/H 持仓不合并。"
                + "XIRR 以实际投入/收回现金流与当前持仓市值为基础，不含未投入的闲置现金。";
        BigDecimal fxRateValue = null;
        String fxPair = null;
        String fxAsOf = null;
        Boolean fxStale = null;
        if (fxService != null) {
            try {
                FxRate fx = fxService.hkdCny();
                if (fx != null && fx.rate() != null && fx.rate().signum() > 0) {
                    fxRateValue = fx.rate();
                    fxPair = "HKD/CNY";
                    fxAsOf = fx.asOf();
                    fxStale = fx.stale();
                }
            } catch (RuntimeException ignored) {
                // FX is strictly optional reference metadata for display
            }
        }
        return new PortfolioSummaryView(fxNote, LocalDateTime.now(ZONE), priceSnapshot.asOf(), currencies,
                fxRateValue, fxPair, fxAsOf, fxStale, prices);
    }

    // ------------------------------------------------------------------ internals

    private Holding resolveHolding(Long userId, TransactionRequest request) {
        if (request == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "流水参数不能为空");
        }
        String market = request.market() == null ? null : request.market().trim().toUpperCase(Locale.ROOT);
        String secid = request.secid() == null ? null : request.secid().trim();
        MarketValidator.validate(market, secid);
        String currency = MarketValidator.currencyOf(market);
        String name = request.stockName() == null ? "" : request.stockName().trim();
        if (name.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "标的名称不能为空");
        }
        if (request.holdingId() != null) {
            Holding holding = portfolioService.findOwnedHolding(userId, request.holdingId());
            if (!market.equals(holding.getMarket()) || !secid.equals(holding.getSecid())) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "holdingId 与 market/secid 不一致");
            }
            return holding;
        }
        Holding existing = holdingMapper.selectByNaturalKey(userId, market, secid);
        if (existing != null) {
            return existing;
        }
        Holding holding = new Holding();
        holding.setUserId(userId);
        holding.setStockName(name);
        holding.setMarket(market);
        holding.setSecid(secid);
        holding.setCurrency(currency);
        holding.setQuantity(ZERO);
        holding.setAverageCost(ZERO);
        try {
            holdingMapper.insert(holding);
        } catch (DuplicateKeyException ex) {
            Holding concurrent = holdingMapper.selectByNaturalKey(userId, market, secid);
            if (concurrent == null) {
                throw ex;
            }
            return concurrent;
        }
        return holding;
    }

    private HoldingTransaction buildEntity(Holding holding, TransactionRequest request) {
        String type = request.txType() == null ? "" : request.txType().trim().toUpperCase(Locale.ROOT);
        if (!PortfolioLedgerEngine.supportedTypes().contains(type)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "txType 仅支持 OPENING / BUY / SELL / DIVIDEND / FEE / ADJUSTMENT");
        }
        BigDecimal quantity = nz(request.quantity());
        BigDecimal price = nz(request.price());
        BigDecimal fee = nz(request.fee());
        if (price.signum() < 0 || fee.signum() < 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "价格与费用不能为负");
        }
        if (List.of(PortfolioLedgerEngine.OPENING, PortfolioLedgerEngine.BUY, PortfolioLedgerEngine.SELL)
                .contains(type) && quantity.signum() <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, type + " 的数量必须大于 0");
        }
        if (PortfolioLedgerEngine.DIVIDEND.equals(type) && request.cashAmount() != null
                && request.cashAmount().signum() < 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "分红金额不能为负");
        }
        if (PortfolioLedgerEngine.FEE.equals(type) && request.cashAmount() != null
                && request.cashAmount().signum() < 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "费用金额不能为负");
        }
        if (PortfolioLedgerEngine.ADJUSTMENT.equals(type)
                && (request.note() == null || request.note().isBlank())) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "调整流水必须填写备注");
        }

        if (PortfolioLedgerEngine.DIVIDEND.equals(type) || PortfolioLedgerEngine.FEE.equals(type)) {
            if (request.cashAmount() != null) {
                // Cash-only events never carry stray share quantities or market prices.
                quantity = BigDecimal.ZERO;
                price = BigDecimal.ZERO;
            }
        }
        HoldingTransaction entity = new HoldingTransaction();
        entity.setUserId(holding.getUserId());
        entity.setHoldingId(holding.getId());
        entity.setStockName(holding.getStockName());
        entity.setMarket(holding.getMarket());
        entity.setSecid(holding.getSecid());
        entity.setCurrency(holding.getCurrency());
        entity.setTxType(type);
        entity.setTradeDate(request.tradeDate());
        entity.setQuantity(quantity.setScale(4, RoundingMode.HALF_UP));
        entity.setPrice(price.setScale(4, RoundingMode.HALF_UP));
        entity.setFee(fee.setScale(4, RoundingMode.HALF_UP));
        entity.setCashAmount(request.cashAmount() == null
                ? null
                : request.cashAmount().setScale(4, RoundingMode.HALF_UP));
        entity.setNote(request.note());
        return entity;
    }

    private void rebuildOne(Long userId, Holding holding) {
        List<HoldingTransaction> transactions = transactionMapper.selectByHoldingOrdered(userId, holding.getId());
        if (transactions.isEmpty()) {
            return;
        }
        PortfolioLedgerEngine.LedgerResult result = ledgerEngine.replay(transactions);
        holding.setQuantity(result.quantity());
        holding.setAverageCost(result.averageCost());
        holdingMapper.updateById(holding);
        for (PortfolioLedgerEngine.SellRealization realization : result.sellRealizations()) {
            transactionMapper.updateRealizedPnl(realization.transactionId(), realization.realizedPnl());
        }
    }

    private PortfolioCashAccount ensureCashForUpdate(Long userId, String currency) {
        PortfolioCashAccount account = cashMapper.selectForUpdate(userId, currency);
        if (account != null) {
            return account;
        }
        try {
            cashMapper.insert(userId, currency, ZERO);
        } catch (DuplicateKeyException ignored) {
            // another request created it concurrently; the SELECT below locks it
        }
        account = cashMapper.selectForUpdate(userId, currency);
        if (account == null) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "现金账户初始化失败");
        }
        return account;
    }

    private BigDecimal cashOf(Long userId, String currency) {
        PortfolioCashAccount account = cashMapper.selectOne(userId, currency);
        return account == null ? ZERO : account.getAvailableCash();
    }

    private PriceSnapshot latestPrices(List<HoldingView> holdings) {
        List<QuoteTarget> targets = holdings.stream()
                .map(holding -> QuoteTarget.of(holding.market(), holding.secid()))
                .toList();
        Map<String, BigDecimal> prices = new HashMap<>();
        String asOf = null;
        for (int start = 0; start < targets.size(); start += QUOTE_CHUNK) {
            int end = Math.min(start + QUOTE_CHUNK, targets.size());
            QuoteBatch batch = quoteService.quotes(targets.subList(start, end));
            if (batch.asOf() != null && (asOf == null || batch.asOf().compareTo(asOf) > 0)) {
                asOf = batch.asOf();
            }
            for (QuoteSnapshot snapshot : batch.items()) {
                if (snapshot.last() == null) {
                    continue;
                }
                try {
                    prices.put(key(snapshot.market(), snapshot.secid()), new BigDecimal(snapshot.last()));
                } catch (NumberFormatException ignored) {
                    // an unparsable quote is treated as missing, never as zero
                }
            }
        }
        return new PriceSnapshot(prices, asOf);
    }

    private record PriceSnapshot(Map<String, BigDecimal> prices, String asOf) {
    }

    private String computeXirr(List<HoldingTransaction> transactions, String currency,
                               BigDecimal terminalValue, LocalDate asOf) {
        List<XirrCalculator.CashFlow> flows = new ArrayList<>();
        for (HoldingTransaction tx : transactions) {
            if (!currency.equals(tx.getCurrency())) {
                continue;
            }
            BigDecimal amount = PortfolioLedgerEngine.OPENING.equals(tx.getTxType())
                    ? nz(tx.getQuantity()).multiply(nz(tx.getPrice())).add(nz(tx.getFee())).negate()
                    : ledgerEngine.cashEffect(tx);
            if (tx.getTradeDate() != null && amount.signum() != 0) {
                flows.add(new XirrCalculator.CashFlow(tx.getTradeDate(), amount));
            }
        }
        BigDecimal result = xirrCalculator.compute(flows, terminalValue, asOf);
        return result == null ? null : result.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private String key(String market, String secid) {
        return market + ":" + secid;
    }

    private BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private TransactionView toView(HoldingTransaction tx) {
        return new TransactionView(tx.getId(), tx.getHoldingId(), tx.getStockName(), tx.getMarket(),
                tx.getSecid(), tx.getCurrency(), tx.getTxType(), tx.getTradeDate(), tx.getQuantity(),
                tx.getPrice(), tx.getFee(), tx.getCashAmount(), tx.getRealizedPnl(), tx.getNote(),
                tx.getCreatedAt());
    }
}
