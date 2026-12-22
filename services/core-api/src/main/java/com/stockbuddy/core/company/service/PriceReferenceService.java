package com.stockbuddy.core.company.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.company.config.CompanyProperties;
import com.stockbuddy.core.company.domain.BlockStatus;
import com.stockbuddy.core.company.domain.MultipleBlock;
import com.stockbuddy.core.company.domain.PriceReferencesView;
import com.stockbuddy.core.company.domain.ValuationBlock;
import com.stockbuddy.core.domain.engine.ReferenceLadderEngine;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.domain.entity.FundamentalSnapshot;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.entity.ValuationSnapshot;
import com.stockbuddy.core.domain.mapper.AiValuationMapper;
import com.stockbuddy.core.domain.mapper.FundamentalSnapshotMapper;
import com.stockbuddy.core.domain.mapper.StockMapper;
import com.stockbuddy.core.quote.domain.LadderLevel;
import com.stockbuddy.core.quote.domain.QuoteBatch;
import com.stockbuddy.core.quote.domain.QuoteSnapshot;
import com.stockbuddy.core.quote.domain.QuoteTarget;
import com.stockbuddy.core.quote.service.QuoteService;
import com.stockbuddy.core.service.ReferenceLadderService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Read-only price reference (design doc §7.4).
 *
 * <p>Three blocks are computed independently and never substitute for each other:
 *
 * <ol>
 *   <li><b>估值块</b> — AI scenario band + weighted value + reference ladder + price position;</li>
 *   <li><b>PE 块</b> — current PE, its historical percentile and the price implied by the
 *       window's median PE × latest EPS;</li>
 *   <li><b>PB 块</b> — the same on PB × latest BVPS.</li>
 * </ol>
 *
 * <p>PE/PB implied prices are only emitted while the quote date and the newest report date
 * are within {@code priceReference.maxGapDays}; beyond that the block is {@code invalid}
 * with the gap stated. A block with missing inputs is {@code missing} with a reason — no
 * approximation is ever produced.
 */
@Service
public class PriceReferenceService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal TWO = BigDecimal.valueOf(2);

    private final StockMapper stockMapper;
    private final AiValuationMapper valuationMapper;
    private final FundamentalSnapshotMapper fundamentalMapper;
    private final ValuationHistoryService historyService;
    private final QuoteService quoteService;
    private final ReferenceLadderService ladderService;
    private final ObjectMapper objectMapper;
    private final CompanyProperties properties;

    public PriceReferenceService(StockMapper stockMapper, AiValuationMapper valuationMapper,
                                 FundamentalSnapshotMapper fundamentalMapper,
                                 ValuationHistoryService historyService, QuoteService quoteService,
                                 ReferenceLadderService ladderService, ObjectMapper objectMapper,
                                 CompanyProperties properties) {
        this.stockMapper = stockMapper;
        this.valuationMapper = valuationMapper;
        this.fundamentalMapper = fundamentalMapper;
        this.historyService = historyService;
        this.quoteService = quoteService;
        this.ladderService = ladderService;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public PriceReferencesView references(Long userId, Long stockId) {
        Stock stock = loadOwned(userId, stockId);
        int windowYears = properties.getPriceReference().getWindowYears();

        QuoteSnapshot quote = quote(stock);
        AiValuation valuation = latestValuation(userId, stock);
        FundamentalSnapshot report = latestReport(stock.getMarket(), stock.getSecid());
        List<ValuationSnapshot> history = historyService.series(stock.getMarket(), stock.getSecid(), windowYears);

        List<BigDecimal> peSamples = history.stream().map(ValuationSnapshot::getPeTtm)
                .filter(Objects::nonNull).toList();
        List<BigDecimal> pbSamples = history.stream().map(ValuationSnapshot::getPb)
                .filter(Objects::nonNull).toList();

        MultipleBlock pe = multipleBlock("PE_TTM", "EPS",
                quote == null ? null : quote.pe(),
                report == null ? null : report.getEps(),
                peSamples, quote, report, stock.getCurrency(), windowYears);
        MultipleBlock pb = multipleBlock("PB_MRQ", "BVPS",
                quote == null ? null : quote.pb(),
                report == null ? null : report.getBvps(),
                pbSamples, quote, report, stock.getCurrency(), windowYears);

        return new PriceReferencesView(
                stock.getId(), stock.getMarket(), stock.getSecid(), stock.getName(), stock.getCurrency(),
                quote == null ? null : quote.asOf(),
                report == null || report.getReportDate() == null ? null : report.getReportDate().toString(),
                valuationBlock(stock, valuation, quote),
                pe,
                pb,
                notes(stock, windowYears));
    }

    private ValuationBlock valuationBlock(Stock stock, AiValuation valuation, QuoteSnapshot quote) {
        if (valuation == null) {
            return ValuationBlock.missing("暂无 AI 估值，无法给出估值块");
        }
        BigDecimal weighted = valuation.getWeightedValue();
        if (weighted == null || weighted.signum() <= 0) {
            return ValuationBlock.invalid("最新估值缺少有效的加权现值");
        }
        ScenarioBand band = band(valuation.getScenariosJson());
        if (band == null) {
            return ValuationBlock.invalid("最新估值缺少 bear/base/bull 三情景结构，不能推导估值带");
        }

        String price = quote == null ? null : quote.last();
        ReferenceLadderEngine.LadderResult ladder = ladderService.fromValuation(valuation, decimal(price));

        if (!ladder.derivable()) {
            // the scenario band itself is real data; only the ladder is refused
            return new ValuationBlock(
                    BlockStatus.OK,
                    "参考分档不可推导（" + ladder.rejectCode() + "）：" + String.join("；", ladder.reasons()),
                    weighted.toPlainString(),
                    band.low(),
                    band.mid(),
                    band.high(),
                    valuation.getDataAsOf() == null ? null : valuation.getDataAsOf().toString(),
                    stock.getCurrency(),
                    price,
                    null,
                    List.of(),
                    List.of(),
                    null);
        }

        return new ValuationBlock(
                BlockStatus.OK,
                null,
                weighted.toPlainString(),
                band.low(),
                band.mid(),
                band.high(),
                valuation.getDataAsOf() == null ? null : valuation.getDataAsOf().toString(),
                stock.getCurrency(),
                price,
                ladder.pricePosition(),
                tiers(ladder.buy()),
                tiers(ladder.sell()),
                ladder.tickRule());
    }

    private MultipleBlock multipleBlock(String label, String basisLabel, String currentText,
                                        BigDecimal basisValue, List<BigDecimal> samples,
                                        QuoteSnapshot quote, FundamentalSnapshot report,
                                        String currency, int windowYears) {
        if (quote == null || currentText == null) {
            return MultipleBlock.missing("缺少当前 " + label + "，无法计算分位");
        }
        BigDecimal current = decimal(currentText);
        if (current == null || current.signum() <= 0) {
            return MultipleBlock.missing("当前 " + label + " 无效，无法计算分位");
        }
        if (report == null || report.getReportDate() == null) {
            return MultipleBlock.missing("缺少最新财报，无法计算" + basisLabel + "对应价格");
        }
        if (basisValue == null || basisValue.signum() <= 0) {
            return MultipleBlock.missing("最新财报缺少 " + basisLabel + "，未输出参考价");
        }
        if (samples.isEmpty()) {
            return MultipleBlock.missing("缺少历史 " + label + " 序列，无法计算分位");
        }

        LocalDate quoteDate = quoteDate(quote);
        long gapDays = Math.abs(ChronoUnit.DAYS.between(report.getReportDate(), quoteDate));
        int maxGap = properties.getPriceReference().getMaxGapDays();
        if (gapDays > maxGap) {
            return MultipleBlock.invalid(
                    "行情日 " + quoteDate + " 与最新财报期 " + report.getReportDate()
                            + " 间隔 " + gapDays + " 天，超过 " + maxGap + " 天，不输出参考价",
                    current.toPlainString());
        }
        int minSamples = properties.getPriceReference().getMinSamples();
        if (samples.size() < minSamples) {
            return MultipleBlock.missing(
                    "历史 " + label + " 样本不足（" + samples.size() + " < " + minSamples + "），无法计算分位");
        }

        BigDecimal median = median(samples);
        BigDecimal percentile = percentile(samples, current);
        BigDecimal implied = median.multiply(basisValue).setScale(3, RoundingMode.HALF_UP);

        return new MultipleBlock(
                BlockStatus.OK,
                null,
                current.toPlainString(),
                percentile.toPlainString(),
                median.toPlainString(),
                implied.toPlainString(),
                currency,
                String.valueOf(windowYears),
                samples.size(),
                "近 " + windowYears + " 年 " + label + " 中位倍数 × 最新 " + basisLabel
                        + "（" + report.getReportDate() + "）");
    }

    private List<String> notes(Stock stock, int windowYears) {
        List<String> notes = new ArrayList<>();
        notes.add("PE/PB 块仅在行情日与最新财报期间隔 ≤ "
                + properties.getPriceReference().getMaxGapDays() + " 天时输出参考价，三块互不替代。");
        notes.add("分位基于自有的近 " + windowYears + " 年日频序列（样本 "
                + properties.getPriceReference().getMinSamples() + " 个起算）。");
        notes.add("参考分档为只读推导，不会自动写入买卖档位。");
        if (MarketValidator.HK_STOCK.equals(stock.getMarket())) {
            notes.add("H 股使用 " + stock.getCurrency() + " 与港股财务口径，不引用 A 股倍数。");
        }
        return notes;
    }

    private List<LadderLevel> tiers(List<ReferenceLadderEngine.LadderTier> tiers) {
        List<LadderLevel> levels = new ArrayList<>(tiers.size());
        for (ReferenceLadderEngine.LadderTier tier : tiers) {
            if (tier.price() != null) {
                levels.add(new LadderLevel(tier.tier(), tier.price().toPlainString()));
            }
        }
        return levels;
    }

    private ScenarioBand band(String scenariosJson) {
        if (scenariosJson == null || scenariosJson.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(scenariosJson);
            if (root != null && root.isTextual()) {
                root = objectMapper.readTree(root.asText());
            }
            JsonNode scenarios = root == null ? null : (root.isArray() ? root : root.path("scenarios"));
            if (scenarios == null || !scenarios.isArray()) {
                return null;
            }
            String low = null;
            String mid = null;
            String high = null;
            for (JsonNode scenario : scenarios) {
                String name = scenario.path("name").asText("").toLowerCase(Locale.ROOT);
                String value = decimalText(scenario.path("value"));
                switch (name) {
                    case "bear" -> low = value;
                    case "base" -> mid = value;
                    case "bull" -> high = value;
                    default -> {
                        // unknown scenario names never land on a band edge
                    }
                }
            }
            if (low == null || mid == null || high == null) {
                return null;
            }
            return new ScenarioBand(low, mid, high);
        } catch (Exception ex) {
            return null;
        }
    }

    private String decimalText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        try {
            BigDecimal value = node.isNumber() ? node.decimalValue() : new BigDecimal(node.asText());
            return value.toPlainString();
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private BigDecimal median(List<BigDecimal> samples) {
        List<BigDecimal> sorted = new ArrayList<>(samples);
        sorted.sort(Comparator.naturalOrder());
        int middle = sorted.size() / 2;
        if (sorted.size() % 2 == 1) {
            return sorted.get(middle);
        }
        return sorted.get(middle - 1).add(sorted.get(middle)).divide(TWO, 4, RoundingMode.HALF_UP);
    }

    private BigDecimal percentile(List<BigDecimal> samples, BigDecimal current) {
        long below = samples.stream().filter(sample -> sample.compareTo(current) <= 0).count();
        return BigDecimal.valueOf(below).multiply(HUNDRED)
                .divide(BigDecimal.valueOf(samples.size()), 2, RoundingMode.HALF_UP);
    }

    private LocalDate quoteDate(QuoteSnapshot quote) {
        String asOf = quote.asOf();
        if (asOf != null) {
            try {
                return OffsetDateTime.parse(asOf).atZoneSameInstant(ZONE).toLocalDate();
            } catch (RuntimeException ignored) {
                try {
                    return LocalDateTime.parse(asOf).toLocalDate();
                } catch (RuntimeException alsoIgnored) {
                    // fall through to today
                }
            }
        }
        return LocalDate.now(ZONE);
    }

    private QuoteSnapshot quote(Stock stock) {
        QuoteBatch batch = quoteService.quotes(List.of(QuoteTarget.of(stock.getMarket(), stock.getSecid())));
        return batch.items().isEmpty() ? null : batch.items().get(0);
    }

    private AiValuation latestValuation(Long userId, Stock stock) {
        List<AiValuation> rows = valuationMapper.selectList(new LambdaQueryWrapper<AiValuation>()
                .eq(AiValuation::getUserId, userId)
                .eq(AiValuation::getMarket, stock.getMarket())
                .eq(AiValuation::getSecid, stock.getSecid())
                .orderByDesc(AiValuation::getCreatedAt)
                .orderByDesc(AiValuation::getId)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private FundamentalSnapshot latestReport(String market, String secid) {
        List<FundamentalSnapshot> rows = fundamentalMapper.selectList(new LambdaQueryWrapper<FundamentalSnapshot>()
                .eq(FundamentalSnapshot::getMarket, market)
                .eq(FundamentalSnapshot::getSecid, secid)
                .orderByDesc(FundamentalSnapshot::getReportDate)
                .orderByDesc(FundamentalSnapshot::getId)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Stock loadOwned(Long userId, Long stockId) {
        Stock stock = stockMapper.selectById(stockId);
        if (stock == null || !userId.equals(stock.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "自选股不存在");
        }
        return stock;
    }

    private BigDecimal decimal(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private record ScenarioBand(String low, String mid, String high) {
    }
}
