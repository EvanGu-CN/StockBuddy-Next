package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.controller.dto.PriceHistoryView;
import com.stockbuddy.core.controller.dto.StockTaxonomy;
import com.stockbuddy.core.controller.dto.StockUpsertRequest;
import com.stockbuddy.core.controller.dto.StockView;
import com.stockbuddy.core.controller.dto.TrashStockView;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.entity.StockPriceHistory;
import com.stockbuddy.core.domain.mapper.StockMapper;
import com.stockbuddy.core.domain.mapper.StockPriceHistoryMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

@Service
public class WatchlistService {

    private final StockMapper stockMapper;
    private final StockPriceHistoryMapper historyMapper;
    private final ObjectMapper objectMapper;
    private final GroupTagService groupTagService;
    private final com.stockbuddy.core.domain.mapper.StockAlertStateMapper alertStateMapper;

    public WatchlistService(StockMapper stockMapper, StockPriceHistoryMapper historyMapper,
                            ObjectMapper objectMapper, GroupTagService groupTagService,
                            com.stockbuddy.core.domain.mapper.StockAlertStateMapper alertStateMapper) {
        this.stockMapper = stockMapper;
        this.historyMapper = historyMapper;
        this.objectMapper = objectMapper;
        this.groupTagService = groupTagService;
        this.alertStateMapper = alertStateMapper;
    }

    public List<StockView> list(Long userId) {
        List<Stock> stocks = activeStocks(userId);
        var taxonomy = groupTagService.taxonomyByStock(userId);
        return stocks.stream()
                .map(stock -> toView(stock, taxonomy.getOrDefault(stock.getId(), StockTaxonomy.EMPTY)))
                .toList();
    }

    /**
     * Active (non-trashed) rows of the caller in stable id order. Exposed for the enhanced
     * list query service; every caller still has to pass its own {@code user_id}.
     */
    public List<Stock> activeStocks(Long userId) {
        return stockMapper.selectList(new LambdaQueryWrapper<Stock>()
                .eq(Stock::getUserId, userId)
                .orderByAsc(Stock::getId));
    }

    @Transactional
    public StockView create(Long userId, StockUpsertRequest request) {
        MarketValidator.validate(request.market(), request.secid());
        ensureNoDuplicate(userId, request.market(), request.secid(), null);

        Stock stock = new Stock();
        stock.setUserId(userId);
        applyRequest(stock, request, null);
        validateEnabledPrices(stock.getBuyLevelsCount(), buyList(stock), stock.getSellLevelsCount(), sellList(stock));
        stock.setDeleted(0);
        stock.setActiveFlag(1);
        stock.setDeletedAt(null);
        try {
            stockMapper.insert(stock);
        } catch (DuplicateKeyException ex) {
            // the DB unique key is the last line of defence against two concurrent adds
            throw new BusinessException(ErrorCode.CONFLICT, "该市场标的自选已存在");
        }

        saveHistory(stock, emptySnapshot(), snapshotOf(stock), "MANUAL");
        applyLegacyGroup(userId, stock, request);
        return toView(stock, groupTagService.taxonomyOf(userId, stock.getId()));
    }

    @Transactional
    public StockView update(Long userId, Long id, StockUpsertRequest request) {
        Stock stock = loadOwned(userId, id);
        MarketValidator.validate(request.market(), request.secid());
        ensureNoDuplicate(userId, request.market(), request.secid(), id);

        Snapshot before = snapshotOf(stock);
        applyRequest(stock, request, stock);
        validateEnabledPrices(stock.getBuyLevelsCount(), buyList(stock), stock.getSellLevelsCount(), sellList(stock));
        persistAllFields(stock);

        saveHistory(stock, before, snapshotOf(stock), "MANUAL");
        resetAlertState(id);
        applyLegacyGroup(userId, stock, request);
        return toView(stock, groupTagService.taxonomyOf(userId, stock.getId()));
    }

    /**
     * Soft delete into the recycle bin (F-02): {@code deleted = 1, active_flag = NULL,
     * deleted_at = NOW()}. The taxonomy links are detached so group/tag counters never
     * include trashed rows; the recycle bin keeps the price ladder history for a restore.
     *
     * <p>Explicit SQL instead of MyBatis-Plus {@code deleteById}: the active unique key
     * contains {@code active_flag}, so only an explicit NULL lets the same
     * (user_id, market, secid) be trashed again later.
     */
    @Transactional
    public void delete(Long userId, Long id) {
        loadOwned(userId, id);
        groupTagService.detachStock(id);
        alertStateMapper.deleteByStockId(id);
        if (stockMapper.softDeleteOwned(userId, id) == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "自选股不存在");
        }
    }

    /**
     * Recycle bin of the caller only. Never exposes another user's trashed rows.
     */
    public List<TrashStockView> trash(Long userId) {
        return stockMapper.selectTrash(userId).stream().map(this::toTrashView).toList();
    }

    /**
     * Restores one trashed row. If an active row already occupies the same
     * (user_id, market, secid) natural key the restore is refused with 409 — silently
     * merging two ladder configurations would be worse than an explicit conflict.
     */
    @Transactional
    public StockView restoreFromTrash(Long userId, Long id) {
        Stock trashed = stockMapper.selectTrashById(userId, id);
        if (trashed == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "回收站中不存在该自选股");
        }
        if (stockMapper.countActive(userId, trashed.getMarket(), trashed.getSecid()) > 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "该标的已有活跃自选，请先删除活跃记录再恢复");
        }
        if (stockMapper.restoreFromTrashOwned(userId, id) == 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "恢复失败，请重试");
        }
        Stock restored = stockMapper.selectById(id);
        if (restored == null) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "恢复后读取自选股失败");
        }
        return toView(restored, groupTagService.taxonomyOf(userId, restored.getId()));
    }

    /**
     * Physical delete, restricted to a row that already sits in the caller's recycle bin.
     * An active row answers 409 (trash it first); another user's row answers 404.
     */
    @Transactional
    public void purge(Long userId, Long id) {
        Stock trashed = stockMapper.selectTrashById(userId, id);
        if (trashed == null) {
            Stock active = stockMapper.selectById(id);
            if (active != null && userId.equals(active.getUserId())) {
                throw new BusinessException(ErrorCode.CONFLICT, "请先移入回收站再彻底删除");
            }
            throw new BusinessException(ErrorCode.NOT_FOUND, "回收站中不存在该自选股");
        }
        groupTagService.detachStock(id);
        alertStateMapper.deleteByStockId(id);
        historyMapper.delete(new LambdaQueryWrapper<StockPriceHistory>()
                .eq(StockPriceHistory::getStockId, id)
                .eq(StockPriceHistory::getUserId, userId));
        if (stockMapper.purgeOwned(userId, id) == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "回收站中不存在该自选股");
        }
    }

    public List<PriceHistoryView> history(Long userId, Long id) {
        loadOwned(userId, id);
        List<StockPriceHistory> rows = historyMapper.selectList(new LambdaQueryWrapper<StockPriceHistory>()
                .eq(StockPriceHistory::getStockId, id)
                .eq(StockPriceHistory::getUserId, userId)
                .orderByDesc(StockPriceHistory::getCreatedAt)
                .orderByDesc(StockPriceHistory::getId));
        return rows.stream()
                .map(row -> new PriceHistoryView(row.getId(), row.getChangeSource(), row.getCreatedAt(), parse(row.getSnapshotJson())))
                .toList();
    }

    @Transactional
    public StockView restore(Long userId, Long id, Long historyId) {
        Stock stock = loadOwned(userId, id);
        StockPriceHistory history = historyMapper.selectById(historyId);
        if (history == null || !id.equals(history.getStockId()) || !userId.equals(history.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "历史版本不存在");
        }
        JsonNode after = parse(history.getSnapshotJson()).path("after");
        if (after.isMissingNode() || after.isNull()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "历史快照缺少可还原状态");
        }
        Snapshot before = snapshotOf(stock);
        applySnapshot(stock, after);
        validateEnabledPrices(stock.getBuyLevelsCount(), buyList(stock), stock.getSellLevelsCount(), sellList(stock));
        persistAllFields(stock);

        saveHistory(stock, before, snapshotOf(stock), "RESTORE");
        resetAlertState(id);
        return toView(stock, groupTagService.taxonomyOf(userId, stock.getId()));
    }

    /**
     * Explicitly writes every editable column (including nulls) so a restore can reproduce
     * a historical snapshot exactly. MyBatis-Plus updateById skips null fields.
     */
    private void persistAllFields(Stock stock) {
        LambdaUpdateWrapper<Stock> wrapper = new LambdaUpdateWrapper<Stock>()
                .eq(Stock::getId, stock.getId())
                .set(Stock::getName, stock.getName())
                .set(Stock::getMarket, stock.getMarket())
                .set(Stock::getSecid, stock.getSecid())
                .set(Stock::getCurrency, stock.getCurrency())
                .set(Stock::getBuyLevelsCount, stock.getBuyLevelsCount())
                .set(Stock::getSellLevelsCount, stock.getSellLevelsCount())
                .set(Stock::getBuyPrice1, stock.getBuyPrice1())
                .set(Stock::getBuyPrice2, stock.getBuyPrice2())
                .set(Stock::getBuyPrice3, stock.getBuyPrice3())
                .set(Stock::getBuyPrice4, stock.getBuyPrice4())
                .set(Stock::getBuyPrice5, stock.getBuyPrice5())
                .set(Stock::getSellPrice1, stock.getSellPrice1())
                .set(Stock::getSellPrice2, stock.getSellPrice2())
                .set(Stock::getSellPrice3, stock.getSellPrice3())
                .set(Stock::getSellPrice4, stock.getSellPrice4())
                .set(Stock::getSellPrice5, stock.getSellPrice5());
        stockMapper.update(null, wrapper);
    }

    /**
     * Explicitly applies a read-only AI reference ladder to the user's stock. This is the
     * only AI-derived write path and it records an AI_APPLY_RESULTS history snapshot.
     */
    @Transactional
    public StockView applyReferenceLadder(Long userId, Long stockId, List<BigDecimal> referenceBuy,
                                          List<BigDecimal> referenceSell) {
        Stock stock = loadOwned(userId, stockId);
        int buyCount = stock.getBuyLevelsCount() == null ? 4 : Math.min(5, Math.max(1, stock.getBuyLevelsCount()));
        int sellCount = stock.getSellLevelsCount() == null ? 3 : Math.min(5, Math.max(1, stock.getSellLevelsCount()));

        Snapshot before = snapshotOf(stock);
        List<BigDecimal> buy = padToFive(referenceBuy);
        List<BigDecimal> sell = padToFive(referenceSell);
        stock.setBuyLevelsCount(buyCount);
        stock.setSellLevelsCount(sellCount);
        setBuy(stock, buy);
        setSell(stock, sell);
        validateEnabledPrices(buyCount, buy, sellCount, sell);
        persistAllFields(stock);
        saveHistory(stock, before, snapshotOf(stock), "AI_APPLY_RESULTS");
        resetAlertState(stockId);
        return toView(stock, groupTagService.taxonomyOf(userId, stock.getId()));
    }

    private List<BigDecimal> padToFive(List<BigDecimal> values) {
        List<BigDecimal> padded = new ArrayList<>(5);
        for (int i = 0; i < 5; i++) {
            padded.add(values != null && i < values.size() ? values.get(i) : null);
        }
        return padded;
    }

    private void applyRequest(Stock stock, StockUpsertRequest request, Stock existing) {
        stock.setName(request.name());
        stock.setMarket(request.market());
        stock.setSecid(request.secid());
        stock.setCurrency(MarketValidator.currencyOf(request.market()));
        stock.setBuyLevelsCount(request.buyLevelsCount());
        stock.setSellLevelsCount(request.sellLevelsCount());

        List<BigDecimal> currentBuy = existing == null ? nullList() : buyList(existing);
        List<BigDecimal> currentSell = existing == null ? nullList() : sellList(existing);
        List<BigDecimal> requestedBuy = Arrays.asList(request.buyPrice1(), request.buyPrice2(),
                request.buyPrice3(), request.buyPrice4(), request.buyPrice5());
        List<BigDecimal> requestedSell = Arrays.asList(request.sellPrice1(), request.sellPrice2(),
                request.sellPrice3(), request.sellPrice4(), request.sellPrice5());

        List<BigDecimal> mergedBuy = mergeDormant(requestedBuy, currentBuy, request.buyLevelsCount());
        List<BigDecimal> mergedSell = mergeDormant(requestedSell, currentSell, request.sellLevelsCount());
        setBuy(stock, mergedBuy);
        setSell(stock, mergedSell);
    }

    /**
     * Enabled levels always come from the request. Levels beyond the enabled count are dormant:
     * a null in the request keeps the previously stored price (never erase dormant prices).
     */
    private List<BigDecimal> mergeDormant(List<BigDecimal> requested, List<BigDecimal> current, int enabledCount) {
        List<BigDecimal> merged = new ArrayList<>(5);
        for (int i = 0; i < 5; i++) {
            BigDecimal value = requested.get(i);
            if (value == null && i >= enabledCount) {
                value = current.get(i);
            }
            merged.add(value);
        }
        return merged;
    }

    private void validateEnabledPrices(int buyCount, List<BigDecimal> buy, int sellCount, List<BigDecimal> sell) {
        if (buyCount < 1 || buyCount > 5 || sellCount < 1 || sellCount > 5) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "买卖启用档位数必须在 1..5");
        }
        for (BigDecimal value : buy) {
            requirePositive(value);
        }
        for (BigDecimal value : sell) {
            requirePositive(value);
        }
        validateSidePrices(buyCount, buy, true, "买入");
        validateSidePrices(sellCount, sell, false, "卖出");
        if (buy.get(0) != null && sell.get(0) != null && buy.get(0).compareTo(sell.get(0)) >= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "最低买入价必须小于最低卖出价");
        }
    }

    private void validateSidePrices(int enabledCount, List<BigDecimal> prices, boolean decreasing, String sideLabel) {
        boolean seenEmpty = false;
        BigDecimal prev = null;
        for (int i = 0; i < enabledCount; i++) {
            BigDecimal curr = prices.get(i);
            if (curr == null) {
                seenEmpty = true;
                continue;
            }
            if (seenEmpty) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "启用的" + sideLabel + "价必须从第 1 档连续填写，不能跳档（" + (i + 1) + " 档前有空缺）");
            }
            if (prev != null) {
                boolean orderOk = decreasing ? prev.compareTo(curr) > 0 : prev.compareTo(curr) < 0;
                if (!orderOk) {
                    String prefix = decreasing ? "buy_" : "sell_";
                    String op = decreasing ? " > " : " < ";
                    String rule = decreasing ? "递减" : "递增";
                    throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                            sideLabel + "价必须严格" + rule + ": " + prefix + i + op + prefix + (i + 1));
                }
            }
            prev = curr;
        }
    }

    private void requirePositive(BigDecimal value) {
        if (value != null && value.signum() <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "买卖价格必须为正数");
        }
    }

    private void ensureNoDuplicate(Long userId, String market, String secid, Long excludeId) {
        if (excludeId != null) {
            Long count = stockMapper.selectCount(new LambdaQueryWrapper<Stock>()
                    .eq(Stock::getUserId, userId)
                    .eq(Stock::getMarket, market)
                    .eq(Stock::getSecid, secid)
                    .ne(Stock::getId, excludeId));
            if (count != null && count > 0) {
                throw new BusinessException(ErrorCode.CONFLICT, "该市场标的自选已存在");
            }
            return;
        }
        if (stockMapper.countActive(userId, market, secid) > 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "该市场标的自选已存在");
        }
    }

    private Stock loadOwned(Long userId, Long id) {
        Stock stock = stockMapper.selectById(id);
        if (stock == null || !userId.equals(stock.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "自选股不存在");
        }
        return stock;
    }

    /**
     * Ownership-checked read used by the portfolio domain when a holding references a
     * watchlist row. A foreign id answers 404, never 403 with existence leaked.
     */
    public Stock findOwnedStock(Long userId, Long id) {
        return loadOwned(userId, id);
    }

    /**
     * Active watchlist row for an exact {@code (market, secid)} pair, or {@code null}.
     * Used by the holding-health snapshot to attach the user's own ladder without leaking
     * another user's configuration.
     */
    public Stock findActiveByKey(Long userId, String market, String secid) {
        List<Stock> rows = stockMapper.selectList(new LambdaQueryWrapper<Stock>()
                .eq(Stock::getUserId, userId)
                .eq(Stock::getMarket, market)
                .eq(Stock::getSecid, secid)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * Any stable ladder change invalidates the alert scan state: the next scan reseeds the
     * current zone instead of replaying crossings that belong to the old ladder.
     */
    private void resetAlertState(Long stockId) {
        alertStateMapper.deleteByStockId(stockId);
    }

    private void saveHistory(Stock stock, Snapshot before, Snapshot after, String source) {        try {
            String json = objectMapper.writeValueAsString(Map.of("before", before, "after", after));
            StockPriceHistory history = new StockPriceHistory();
            history.setStockId(stock.getId());
            history.setUserId(stock.getUserId());
            history.setChangeSource(source);
            history.setSnapshotJson(json);
            historyMapper.insert(history);
        } catch (JsonProcessingException ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "档位快照序列化失败");
        }
    }

    private Snapshot snapshotOf(Stock stock) {
        return new Snapshot(stock.getBuyLevelsCount(), stock.getSellLevelsCount(), buyList(stock), sellList(stock));
    }

    private Snapshot emptySnapshot() {
        return new Snapshot(0, 0, nullList(), nullList());
    }

    private void applySnapshot(Stock stock, JsonNode after) {
        int buyCount = after.path("buyLevelsCount").asInt();
        int sellCount = after.path("sellLevelsCount").asInt();
        if (buyCount < 1 || buyCount > 5 || sellCount < 1 || sellCount > 5) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "历史快照档位数非法");
        }
        stock.setBuyLevelsCount(buyCount);
        stock.setSellLevelsCount(sellCount);
        setBuy(stock, readArray(after.path("buy")));
        setSell(stock, readArray(after.path("sell")));
    }

    private List<BigDecimal> readArray(JsonNode node) {
        List<BigDecimal> values = new ArrayList<>(5);
        for (int i = 0; i < 5; i++) {
            JsonNode item = node.path(i);
            values.add(item.isMissingNode() || item.isNull() ? null : item.decimalValue());
        }
        return values;
    }

    private JsonNode parse(String json) {
        try {
            JsonNode node = objectMapper.readTree(json == null ? "{}" : json);
            // H2 JSON columns wrap setString payloads as JSON string scalars; unwrap once.
            if (node != null && node.isTextual()) {
                node = objectMapper.readTree(node.asText());
            }
            return node == null ? NullNode.getInstance() : node;
        } catch (JsonProcessingException ex) {
            return NullNode.getInstance();
        }
    }

    private List<BigDecimal> buyList(Stock stock) {
        return Arrays.asList(stock.getBuyPrice1(), stock.getBuyPrice2(), stock.getBuyPrice3(),
                stock.getBuyPrice4(), stock.getBuyPrice5());
    }

    private List<BigDecimal> sellList(Stock stock) {
        return Arrays.asList(stock.getSellPrice1(), stock.getSellPrice2(), stock.getSellPrice3(),
                stock.getSellPrice4(), stock.getSellPrice5());
    }

    private List<BigDecimal> nullList() {
        return Arrays.asList(null, null, null, null, null);
    }

    private void setBuy(Stock stock, List<BigDecimal> values) {
        stock.setBuyPrice1(values.get(0));
        stock.setBuyPrice2(values.get(1));
        stock.setBuyPrice3(values.get(2));
        stock.setBuyPrice4(values.get(3));
        stock.setBuyPrice5(values.get(4));
    }

    private void setSell(Stock stock, List<BigDecimal> values) {
        stock.setSellPrice1(values.get(0));
        stock.setSellPrice2(values.get(1));
        stock.setSellPrice3(values.get(2));
        stock.setSellPrice4(values.get(3));
        stock.setSellPrice5(values.get(4));
    }

    private StockView toView(Stock s, StockTaxonomy taxonomy) {
        return StockViewAssembler.assemble(s, taxonomy, WatchlistEnrichment.EMPTY);
    }

    private TrashStockView toTrashView(Stock s) {
        return new TrashStockView(s.getId(), s.getName(), s.getMarket(), s.getSecid(), s.getCurrency(),
                s.getBuyLevelsCount() == null ? 0 : s.getBuyLevelsCount(),
                s.getSellLevelsCount() == null ? 0 : s.getSellLevelsCount(),
                s.getDeletedAt(), s.getCreatedAt(), s.getUpdatedAt());
    }

    /**
     * Old clients still send {@code groupName}; it is honoured by ensuring that group exists
     * and making it the stock's only group. A blank value leaves the memberships untouched.
     */    private void applyLegacyGroup(Long userId, Stock stock, StockUpsertRequest request) {
        String groupName = request.groupName();
        if (groupName == null || groupName.isBlank()) {
            return;
        }
        groupTagService.assignToGroupName(userId, stock.getId(), groupName.trim());
    }

    private record Snapshot(int buyLevelsCount, int sellLevelsCount,
                            List<BigDecimal> buy, List<BigDecimal> sell) {
    }
}
