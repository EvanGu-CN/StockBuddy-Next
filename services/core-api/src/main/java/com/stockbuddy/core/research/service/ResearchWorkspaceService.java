package com.stockbuddy.core.research.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.domain.entity.AhPair;
import com.stockbuddy.core.domain.entity.ResearchReport;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.mapper.AhPairMapper;
import com.stockbuddy.core.domain.mapper.ResearchReportMapper;
import com.stockbuddy.core.domain.mapper.StockMapper;
import com.stockbuddy.core.research.domain.CreateReportRequest;
import com.stockbuddy.core.research.domain.DiscoveryView;
import com.stockbuddy.core.research.domain.ResearchReportDetail;
import com.stockbuddy.core.research.domain.SaveDiscoveryRequest;
import com.stockbuddy.core.research.domain.SaveNewsDigestRequest;
import com.stockbuddy.core.research.domain.WatchlistNewsFeedView;
import com.stockbuddy.core.research.domain.WatchlistNewsItemView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 研究栏目（N-03）：自选动态与主题发现。
 *
 * <p>两条链路都刻意保持「只搬运 + 只归集」：自选动态的四行摘要逐字段来自公告原文，
 * 发现机会的候选只来自调用者自己的自选、研报库与 A/H 双重上市清单。系统不对公告下结论，
 * 也不把候选说成全市场扫描结果。
 */
@Service
public class ResearchWorkspaceService {

    private static final Logger log = LoggerFactory.getLogger(ResearchWorkspaceService.class);

    private static final int MAX_WATCHLIST = 8;
    private static final int MAX_REPORTS = 200;
    private static final int MAX_POOL = 40;
    private static final int DEFAULT_PER_ITEM = 6;

    private static final Map<String, String> EVENT_LABELS = Map.ofEntries(
            Map.entry("ANNUAL_REPORT", "年度报告"),
            Map.entry("INTERIM_REPORT", "半年度报告"),
            Map.entry("QUARTERLY_REPORT", "季度报告"),
            Map.entry("EARNINGS_FORECAST", "业绩预告"),
            Map.entry("EARNINGS_FLASH", "业绩快报"),
            Map.entry("DIVIDEND", "利润分配 / 分红"),
            Map.entry("BUYBACK", "回购"),
            Map.entry("INCREASE_HOLDING", "增持"),
            Map.entry("DECREASE_HOLDING", "减持"),
            Map.entry("EQUITY_INCENTIVE", "股权激励"),
            Map.entry("MAJOR_CONTRACT", "重大合同"),
            Map.entry("LITIGATION", "诉讼 / 仲裁"),
            Map.entry("GUARANTEE", "担保"),
            Map.entry("PLEDGE", "股权质押"),
            Map.entry("RELATED_PARTY", "关联交易"),
            Map.entry("SUSPENSION", "停牌"),
            Map.entry("INQUIRY", "监管问询"),
            Map.entry("PENALTY", "处罚"),
            Map.entry("BOARD_RESOLUTION", "董事会决议"),
            Map.entry("SHAREHOLDER_MEETING", "股东大会"),
            Map.entry("CIRCULAR", "通函"),
            Map.entry("ANNOUNCEMENT", "公告"));

    private final StockMapper stockMapper;
    private final ResearchReportMapper reportMapper;
    private final AhPairMapper pairMapper;
    private final AiEngineClient aiEngineClient;
    private final ResearchLibraryService researchLibraryService;
    private final ZoneId zone;

    public ResearchWorkspaceService(StockMapper stockMapper, ResearchReportMapper reportMapper,
                                    AhPairMapper pairMapper, AiEngineClient aiEngineClient,
                                    ResearchLibraryService researchLibraryService,
                                    @Value("${stockbuddy.market.timezone:Asia/Shanghai}") String timezone) {
        this.stockMapper = stockMapper;
        this.reportMapper = reportMapper;
        this.pairMapper = pairMapper;
        this.aiEngineClient = aiEngineClient;
        this.researchLibraryService = researchLibraryService;
        this.zone = ZoneId.of(timezone);
    }

    // ------------------------------------------------------------------ 自选动态

    public WatchlistNewsFeedView watchlistNews(Long userId, int perItem) {
        int limit = perItem <= 0 ? DEFAULT_PER_ITEM : Math.min(perItem, 10);
        List<Stock> stocks = stockMapper.selectList(new LambdaQueryWrapper<Stock>()
                .eq(Stock::getUserId, userId)
                .orderByDesc(Stock::getUpdatedAt)
                .last("LIMIT " + MAX_WATCHLIST));
        String generatedAt = LocalDateTime.now(zone).toString();
        if (stocks.isEmpty()) {
            return new WatchlistNewsFeedView("CNINFO+HKEX", generatedAt, List.of(), List.of(),
                    0, limit, "自选为空：先加入自选股，才能汇聚其公告与新闻。");
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (Stock stock : stocks) {
            items.add(Map.of("market", stock.getMarket(), "secid", stock.getSecid(),
                    "stockName", stock.getName()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("perItem", limit);

        Map<String, Object> response;
        try {
            response = aiEngineClient.watchlistNews(body);
        } catch (RuntimeException ex) {
            log.warn("watchlist news upstream failed: {}", ex.toString());
            return new WatchlistNewsFeedView("CNINFO+HKEX", generatedAt, List.of(),
                    failuresOf(stocks, "公告源暂不可用"), 0, limit,
                    "公告源调用失败：" + (ex.getMessage() == null ? "上游不可用" : ex.getMessage()));
        }

        List<WatchlistNewsItemView> views = new ArrayList<>();
        for (Object element : listOf(response.get("items"))) {
            if (element instanceof Map<?, ?> raw) {
                WatchlistNewsItemView view = toNewsView(raw);
                if (view != null) {
                    views.add(view);
                }
            }
        }
        views.sort((left, right) -> nullSafe(right.publishedAt()).compareTo(nullSafe(left.publishedAt())));

        List<WatchlistNewsFeedView.Failure> failures = new ArrayList<>();
        for (Object element : listOf(response.get("failures"))) {
            if (element instanceof Map<?, ?> raw) {
                failures.add(new WatchlistNewsFeedView.Failure(
                        text(raw.get("secid")), text(raw.get("stockName")), text(raw.get("reason"))));
            }
        }
        int skipped = number(response.get("skipped"));
        String note = views.isEmpty()
                ? "本次没有取到可展示的公告；失败原因见下方列表，未用占位内容填充。"
                : "四行摘要逐字段取自公告原文（类型/时间/金额/链接），未做改写或推测。";
        return new WatchlistNewsFeedView(text(response.get("source")), generatedAt, views,
                failures, skipped, limit, note);
    }

    public ResearchReportDetail saveNewsDigest(Long userId, SaveNewsDigestRequest request) {
        MarketValidator.validate(request.market(), request.secid());
        String label = EVENT_LABELS.getOrDefault(
                request.eventType() == null ? "" : request.eventType(), "公告");
        String content = """
                # %s

                - 标的：%s（%s %s）
                - 事件类型：%s
                - 披露时间：%s
                - 关键金额：%s
                - 原文：%s

                > 四行摘要直接取自公告原文；系统未对公告内容做改写、翻译或推测，也未据此给出买卖建议。
                """.formatted(request.title(), request.stockName(), request.market(),
                request.secid(), label, nullSafeText(request.publishedAt(), "上游未提供"),
                amountText(request.keyAmount()),
                nullSafeText(request.url(), "公告未提供链接"));
        return researchLibraryService.create(userId, new CreateReportRequest(
                "公告札记：" + request.title(),
                "自选动态：" + request.stockName() + " · " + label,
                request.market(), request.secid(), "NEWS_DIGEST", content, null));
    }

    // ------------------------------------------------------------------ 发现机会

    public DiscoveryView discover(Long userId, String theme) {
        String value = theme == null ? "" : theme.trim();
        List<String> tokens = tokensOf(value);

        Map<String, Candidate> pool = new LinkedHashMap<>();
        List<Stock> stocks = stockMapper.selectList(new LambdaQueryWrapper<Stock>()
                .eq(Stock::getUserId, userId)
                .orderByDesc(Stock::getUpdatedAt)
                .last("LIMIT " + MAX_POOL));
        for (Stock stock : stocks) {
            candidate(pool, stock.getMarket(), stock.getSecid(), stock.getName(), "自选股")
                    .inWatchlist = true;
        }

        List<ResearchReport> reports = reportMapper.selectList(new LambdaQueryWrapper<ResearchReport>()
                .eq(ResearchReport::getUserId, userId)
                .orderByDesc(ResearchReport::getCreatedAt)
                .last("LIMIT " + MAX_REPORTS));
        for (ResearchReport report : reports) {
            if (report.getMarket() == null || report.getSecid() == null) {
                continue;
            }
            Candidate target = candidate(pool, report.getMarket(), report.getSecid(),
                    report.getTitle() == null ? report.getSecid() : report.getTitle(), "研报库");
            target.reportTitles.add(report.getTitle() == null ? "（无标题）" : report.getTitle());
        }

        for (AhPair pair : pairMapper.selectList(null)) {
            if (pair.getAMarket() != null && pair.getASecid() != null) {
                candidate(pool, pair.getAMarket(), pair.getASecid(),
                        pair.getCompanyName() == null ? pair.getASecid() : pair.getCompanyName(),
                        "A/H 双重上市").companyName = pair.getCompanyName();
            }
            if (pair.getHMarket() != null && pair.getHSecid() != null) {
                candidate(pool, pair.getHMarket(), pair.getHSecid(),
                        pair.getCompanyName() == null ? pair.getHSecid() : pair.getCompanyName(),
                        "A/H 双重上市").companyName = pair.getCompanyName();
            }
        }

        List<DiscoveryView.Candidate> matched = new ArrayList<>();
        for (Candidate candidate : pool.values()) {
            List<String> reasons = new ArrayList<>();
            if (candidate.inWatchlist) {
                reasons.add("已在自选");
            }
            if (candidate.sources.contains("研报库")) {
                reasons.add("研报库：" + candidate.reportTitles.get(0));
            }
            if (candidate.sources.contains("A/H 双重上市")) {
                reasons.add("A/H 双重上市：" + nullSafeText(candidate.companyName, candidate.name));
            }
            List<String> hits = new ArrayList<>();
            if (!tokens.isEmpty()) {
                for (String token : tokens) {
                    if (contains(candidate.name, token)) {
                        hits.add("名称命中「" + token + "」");
                    } else {
                        for (String title : candidate.reportTitles) {
                            if (contains(title, token)) {
                                hits.add("研报标题命中「" + token + "」");
                                break;
                            }
                        }
                    }
                    if (candidate.companyName != null && contains(candidate.companyName, token)) {
                        hits.add("A/H 公司名命中「" + token + "」");
                    }
                }
            }
            boolean keep = tokens.isEmpty() || !hits.isEmpty();
            if (!keep) {
                continue;
            }
            reasons.addAll(0, new LinkedHashSet<>(hits));
            if (reasons.isEmpty()) {
                reasons.add("候选池成员");
            }
            matched.add(new DiscoveryView.Candidate(candidate.market, candidate.secid,
                    candidate.name, candidate.inWatchlist, reasons,
                    String.join(" / ", candidate.sources)));
        }

        List<String> suggestions = matched.isEmpty()
                ? List.of("换个更短的主题词（例如「银行」「平安」）",
                          "先为目标标的生成一份深度研报，研报标题会进入候选池",
                          "把标的加入自选后，它会直接出现在候选池里")
                : List.of();

        String note = "候选池 = 你的自选 + 研报库标的 + A/H 双重上市清单（共 " + pool.size()
                + " 个实体）；未接入全市场行业成分源，因此这不是全市场扫描。";
        return new DiscoveryView(value, matched, pool.size(), note, suggestions);
    }

    public ResearchReportDetail saveDiscovery(Long userId, SaveDiscoveryRequest request) {
        MarketValidator.validate(request.market(), request.secid());
        StringBuilder content = new StringBuilder();
        content.append("# 主题「").append(request.theme()).append("」候选：")
                .append(request.name()).append("\n\n");
        content.append("- 标的：").append(request.name()).append("（")
                .append(request.market()).append(' ').append(request.secid()).append("）\n");
        content.append("- 候选理由：\n");
        for (String reason : request.reasons() == null ? List.<String>of() : request.reasons()) {
            content.append("  - ").append(reason).append('\n');
        }
        content.append("- 候选池口径：")
                .append(nullSafeText(request.universeNote(), "自选 + 研报库 + A/H 双重上市清单"))
                .append("\n\n");
        content.append("> 本成果由主题筛选生成，只说明「为什么进入候选」，不构成买卖建议；")
                .append("买卖档位仍由用户在自选页手工配置。\n");
        return researchLibraryService.create(userId, new CreateReportRequest(
                "主题候选：" + request.theme() + " · " + request.name(),
                "发现机会：" + request.name(), request.market(), request.secid(),
                "DISCOVERY", content.toString(), null));
    }

    // ------------------------------------------------------------------ helpers

    private WatchlistNewsItemView toNewsView(Map<?, ?> raw) {
        String market = text(raw.get("market"));
        String secid = text(raw.get("secid"));
        String title = text(raw.get("title"));
        if (market == null || secid == null || title == null) {
            return null;
        }
        String eventType = text(raw.get("eventType"));
        String label = EVENT_LABELS.getOrDefault(eventType == null ? "" : eventType, "公告");
        String publishedAt = text(raw.get("publishedAt"));
        String keyAmount = text(raw.get("keyAmount"));
        String url = text(raw.get("url"));
        String stockName = nullSafeText(text(raw.get("stockName")), secid);
        List<String> digest = List.of(
                "事件类型：" + label,
                "披露时间：" + nullSafeText(publishedAt, "上游未提供"),
                "关键金额：" + amountText(keyAmount),
                "原文：" + nullSafeText(url, "公告未提供链接"));
        return new WatchlistNewsItemView(market, secid, stockName, title, eventType, label,
                publishedAt, keyAmount, url, digest);
    }

    private static List<WatchlistNewsFeedView.Failure> failuresOf(List<Stock> stocks, String reason) {
        List<WatchlistNewsFeedView.Failure> failures = new ArrayList<>();
        for (Stock stock : stocks) {
            failures.add(new WatchlistNewsFeedView.Failure(stock.getSecid(), stock.getName(), reason));
        }
        return failures;
    }

    /** 金额只在原文给出明确单位时展示，按亿/万缩写并保留原值口径说明。 */
    private static String amountText(String value) {
        if (value == null || value.isBlank()) {
            return "标题未包含金额（不估算）";
        }
        try {
            BigDecimal amount = new BigDecimal(value.trim());
            BigDecimal absolute = amount.abs();
            if (absolute.compareTo(BigDecimal.valueOf(100000000L)) >= 0) {
                return amount.divide(BigDecimal.valueOf(100000000L), 2, RoundingMode.HALF_UP)
                        .stripTrailingZeros().toPlainString() + " 亿（标题原文提取）";
            }
            if (absolute.compareTo(BigDecimal.valueOf(10000L)) >= 0) {
                return amount.divide(BigDecimal.valueOf(10000L), 2, RoundingMode.HALF_UP)
                        .stripTrailingZeros().toPlainString() + " 万（标题原文提取）";
            }
            return amount.stripTrailingZeros().toPlainString() + " 元（标题原文提取）";
        } catch (NumberFormatException ex) {
            return value;
        }
    }

    private static Candidate candidate(Map<String, Candidate> pool, String market, String secid,
                                       String name, String source) {
        String key = market + ":" + secid;
        return pool.computeIfAbsent(key, ignored -> new Candidate(market, secid, name, source));
    }

    private static List<String> tokensOf(String theme) {
        if (theme.isBlank()) {
            return List.of();
        }
        Set<String> tokens = new LinkedHashSet<>();
        for (String token : theme.split("[\\s,，、;；]+")) {
            if (!token.isBlank() && token.length() <= 20) {
                tokens.add(token);
            }
        }
        return List.copyOf(tokens);
    }

    private static boolean contains(String text, String token) {
        return text != null && token != null && !token.isBlank()
                && text.toLowerCase(Locale.ROOT).contains(token.toLowerCase(Locale.ROOT));
    }

    private static List<?> listOf(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    private static int number(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() || "null".equals(text) ? null : text;
    }

    private static String nullSafeText(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String nullSafe(String value) {
        return value == null ? "" : value;
    }

    /** 可变候选，仅在方法内使用。 */
    private static final class Candidate {
        private final String market;
        private final String secid;
        private final String name;
        private final Set<String> sources = new LinkedHashSet<>();
        private final List<String> reportTitles = new ArrayList<>();
        private boolean inWatchlist;
        private String companyName;

        private Candidate(String market, String secid, String name, String source) {
            this.market = market;
            this.secid = secid;
            this.name = name;
            this.sources.add(source);
        }
    }
}
