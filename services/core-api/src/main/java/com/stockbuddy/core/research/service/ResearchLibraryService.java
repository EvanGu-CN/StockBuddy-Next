package com.stockbuddy.core.research.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.ReportTextSanitizer;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.domain.entity.ResearchReport;
import com.stockbuddy.core.domain.entity.ResearchReportRevision;
import com.stockbuddy.core.domain.mapper.AiValuationMapper;
import com.stockbuddy.core.domain.mapper.ResearchReportLinkMapper;
import com.stockbuddy.core.domain.mapper.ResearchReportMapper;
import com.stockbuddy.core.domain.mapper.ResearchReportRevisionMapper;
import com.stockbuddy.core.research.domain.AddRevisionRequest;
import com.stockbuddy.core.research.domain.CreateReportRequest;
import com.stockbuddy.core.research.domain.ResearchLibraryItem;
import com.stockbuddy.core.research.domain.ResearchReportDetail;
import com.stockbuddy.core.research.domain.RevisionView;
import com.stockbuddy.core.research.domain.ValuationLibraryDetail;
import com.stockbuddy.core.domain.engine.ReferenceLadderEngine;
import com.stockbuddy.core.service.HtmlSanitizerService;
import com.stockbuddy.core.service.ReferenceLadderService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Research library (J-01): unified read model over {@code research_reports} plus the
 * read-only {@code ai_valuations} view, immutable revision history, Markdown download and
 * logical delete. Every access is bound to the caller's {@code user_id}.
 */
@Service
public class ResearchLibraryService {

    private static final Set<String> WRITABLE_SOURCE_TYPES =
            Set.of("IMPORT", "DEEP_RESEARCH", "ASK_DYP", "NEWS_DIGEST", "DISCOVERY");
    private static final int MAX_CONTENT_CHARS = 200_000;
    private static final DateTimeFormatter MARKDOWN_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final ResearchReportMapper reportMapper;
    private final ResearchReportRevisionMapper revisionMapper;
    private final ResearchReportLinkMapper linkMapper;
    private final AiValuationMapper valuationMapper;
    private final HtmlSanitizerService sanitizer;
    private final ObjectMapper objectMapper;
    @Nullable
    private final ReferenceLadderService referenceLadderService;

    @Value("${stockbuddy.valuation.engine-version:v2.0.0}")
    private String engineVersion;

    public ResearchLibraryService(ResearchReportMapper reportMapper,
                                  ResearchReportRevisionMapper revisionMapper,
                                  ResearchReportLinkMapper linkMapper,
                                  AiValuationMapper valuationMapper,
                                  HtmlSanitizerService sanitizer,
                                  ObjectMapper objectMapper) {
        this(reportMapper, revisionMapper, linkMapper, valuationMapper, sanitizer, objectMapper, null);
    }

    @Autowired
    public ResearchLibraryService(ResearchReportMapper reportMapper,
                                  ResearchReportRevisionMapper revisionMapper,
                                  ResearchReportLinkMapper linkMapper,
                                  AiValuationMapper valuationMapper,
                                  HtmlSanitizerService sanitizer,
                                  ObjectMapper objectMapper,
                                  @Nullable ReferenceLadderService referenceLadderService) {
        this.reportMapper = reportMapper;
        this.revisionMapper = revisionMapper;
        this.linkMapper = linkMapper;
        this.valuationMapper = valuationMapper;
        this.sanitizer = sanitizer;
        this.objectMapper = objectMapper;
        this.referenceLadderService = referenceLadderService;
    }

    public List<ResearchLibraryItem> list(Long userId, String sourceType, String market, String secid,
                                          String keyword, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        String normalizedSource = normalize(sourceType);
        List<ResearchLibraryItem> items = new ArrayList<>();

        if (normalizedSource == null || !"VALUATION".equals(normalizedSource)) {
            LambdaQueryWrapper<ResearchReport> wrapper = new LambdaQueryWrapper<ResearchReport>()
                    .eq(ResearchReport::getUserId, userId)
                    .eq(normalizedSource != null, ResearchReport::getSourceType, normalizedSource)
                    .eq(market != null && !market.isBlank(), ResearchReport::getMarket, market)
                    .eq(secid != null && !secid.isBlank(), ResearchReport::getSecid, secid)
                    .orderByDesc(ResearchReport::getCreatedAt)
                    .orderByDesc(ResearchReport::getId)
                    .last("LIMIT " + safeLimit);
            String q = keyword == null ? null : keyword.trim();
            if (q != null && !q.isEmpty()) {
                wrapper.and(w -> w.like(ResearchReport::getTitle, q)
                        .or().like(ResearchReport::getSummary, q)
                        .or().like(ResearchReport::getSecid, q));
            }
            for (ResearchReport report : reportMapper.selectList(wrapper)) {
                items.add(toItem(report));
            }
        }

        if (normalizedSource == null || "VALUATION".equals(normalizedSource)) {
            String q = keyword == null ? null : keyword.trim();
            LambdaQueryWrapper<AiValuation> wrapper = new LambdaQueryWrapper<AiValuation>()
                    .eq(AiValuation::getUserId, userId)
                    .eq(market != null && !market.isBlank(), AiValuation::getMarket, market)
                    .eq(secid != null && !secid.isBlank(), AiValuation::getSecid, secid)
                    .like(q != null && !q.isEmpty(), AiValuation::getStockName, q)
                    .orderByDesc(AiValuation::getCreatedAt)
                    .orderByDesc(AiValuation::getId)
                    .last("LIMIT " + safeLimit);
            for (AiValuation valuation : valuationMapper.selectList(wrapper)) {
                items.add(toValuationItem(valuation));
            }
        }

        items.sort(Comparator.comparing(ResearchLibraryItem::createdAt,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(ResearchLibraryItem::id, Comparator.reverseOrder()));
        return items.size() > safeLimit ? List.copyOf(items.subList(0, safeLimit)) : List.copyOf(items);
    }

    @Transactional
    public ResearchReportDetail create(Long userId, CreateReportRequest request) {
        MarketValidator.validate(request.market(), request.secid());
        String sourceType = normalize(request.sourceType());
        if (sourceType == null) {
            sourceType = "IMPORT";
        }
        if (!WRITABLE_SOURCE_TYPES.contains(sourceType)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "sourceType 仅支持 IMPORT / DEEP_RESEARCH / ASK_DYP / NEWS_DIGEST / DISCOVERY");
        }
        String content = requireContent(request.contentMd());

        ResearchReport report = new ResearchReport();
        report.setUserId(userId);
        report.setMarket(request.market());
        report.setSecid(request.secid());
        report.setSourceType(sourceType);
        report.setTitle(request.title().trim());
        report.setSummary(truncate(ReportTextSanitizer.cleanSummary(request.summary()), 500));
        report.setReportMarkdown(content);
        report.setSanitizedHtml(sanitizer.sanitize(content));
        report.setCitationsJson(request.citationsJson());
        report.setToolStepsUsed(0);
        report.setNumericMismatch(0);
        report.setStatus("ACTIVE");
        report.setCreatedAt(LocalDateTime.now());
        reportMapper.insert(report);

        ResearchReportRevision revision = insertRevision(report.getId(), 1, content,
                request.citationsJson(), null);
        report.setCurrentRevisionId(revision.getId());
        reportMapper.updateById(report);

        linkMapper.insertOne(report.getId(), "STOCK", request.market() + ":" + request.secid());

        return detail(userId, report.getId());
    }

    @Transactional
    public ResearchReportDetail addRevision(Long userId, Long reportId, AddRevisionRequest request) {
        ResearchReport report = loadOwned(userId, reportId);
        String content = requireContent(request.contentMd());
        // a report written before J-01 has no history yet: seed revision 1 from its current body
        ensureRevisionOne(report);
        int nextNo = revisionMapper.maxRevisionNo(reportId) + 1;
        ResearchReportRevision revision = insertRevision(reportId, nextNo, content,
                request.citationsJson(), request.modelName());
        report.setCurrentRevisionId(revision.getId());
        report.setReportMarkdown(content);
        report.setSanitizedHtml(sanitizer.sanitize(content));
        if (request.citationsJson() != null) {
            report.setCitationsJson(request.citationsJson());
        }
        reportMapper.updateById(report);
        return detail(userId, reportId);
    }

    public ResearchReportDetail detail(Long userId, Long reportId) {
        ResearchReport report = loadOwned(userId, reportId);
        List<RevisionView> revisions = revisions(userId, reportId);
        Integer currentNo = revisions.stream()
                .filter(view -> view.id().equals(report.getCurrentRevisionId()))
                .map(RevisionView::revisionNo)
                .findFirst()
                .orElse(revisions.isEmpty() ? null : revisions.get(revisions.size() - 1).revisionNo());
        return new ResearchReportDetail(report.getId(), report.getSourceType(), report.getMethodType(),
                report.getTitle(), ReportTextSanitizer.cleanSummary(report.getSummary()), report.getMarket(), report.getSecid(),
                report.getStatus(), report.getCurrentRevisionId(), currentNo, report.getReportMarkdown(),
                report.getSanitizedHtml(), report.getCitationsJson(), report.getAgentTraceJson(),
                revisions, report.getCreatedAt());
    }

    public List<RevisionView> revisions(Long userId, Long reportId) {
        ResearchReport report = loadOwned(userId, reportId);
        ensureRevisionOne(report);
        return revisionMapper.selectList(new LambdaQueryWrapper<ResearchReportRevision>()
                        .eq(ResearchReportRevision::getReportId, reportId)
                        .orderByAsc(ResearchReportRevision::getRevisionNo))
                .stream()
                .map(this::toRevisionView)
                .toList();
    }

    public DownloadPayload download(Long userId, Long reportId) {
        ResearchReport report = loadOwned(userId, reportId);
        ensureRevisionOne(report);
        int revisionNo = revisionMapper.maxRevisionNo(reportId);
        String filename = "research-report-" + reportId + "-rev" + Math.max(revisionNo, 1) + ".md";
        String export = ReportTextSanitizer.exportMarkdown(report.getReportMarkdown(), report.getCitationsJson());
        return new DownloadPayload(filename, export.getBytes(StandardCharsets.UTF_8));
    }

    @Transactional
    public void delete(Long userId, Long reportId) {
        loadOwned(userId, reportId);
        // logical delete: revisions and links stay for auditing, the row leaves the library
        reportMapper.deleteById(reportId);
    }

    /**
     * M-05 read-only valuation detail. Ownership is enforced here so a valuation of another user
     * is indistinguishable from a missing one (404), and nothing is ever copied into
     * {@code research_reports}: the library keeps showing the valuation table as it is.
     */
    public ValuationLibraryDetail valuationDetail(Long userId, Long valuationId) {
        return toValuationDetail(loadOwnedValuation(userId, valuationId));
    }

    /**
     * Markdown export of the same read-only valuation. The document is rendered from the stored
     * row (weighted value, scenarios, citations, Stage 1 memo) so the download can never drift
     * from what the detail endpoint returns.
     */
    public DownloadPayload downloadValuation(Long userId, Long valuationId) {
        AiValuation valuation = loadOwnedValuation(userId, valuationId);
        String markdown = renderValuationMarkdown(valuation);
        return new DownloadPayload("valuation-" + valuationId + ".md",
                markdown.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ internals

    private AiValuation loadOwnedValuation(Long userId, Long valuationId) {
        AiValuation valuation = valuationMapper.selectById(valuationId);
        if (valuation == null || !userId.equals(valuation.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "估值成果不存在");
        }
        return valuation;
    }

    private ValuationLibraryDetail toValuationDetail(AiValuation valuation) {
        List<java.math.BigDecimal> referenceBuy = List.of();
        List<java.math.BigDecimal> referenceSell = List.of();
        String tickRule = null;
        if (referenceLadderService != null) {
            try {
                ReferenceLadderEngine.LadderResult ladder = referenceLadderService.fromValuation(valuation, null);
                if (ladder != null && ladder.derivable()) {
                    tickRule = ladder.tickRule();
                    referenceBuy = ladder.buyPrices() == null ? List.of() : ladder.buyPrices();
                    referenceSell = ladder.sellPrices() == null ? List.of() : ladder.sellPrices();
                }
            } catch (RuntimeException ignored) {
                // Keep valuation detail readable even if ladder derivation cannot run
            }
        }
        return new ValuationLibraryDetail(valuation.getId(), valuation.getMarket(), valuation.getSecid(),
                valuation.getStockName(), valuation.getCurrency(), valuation.getWeightedValue(),
                valuation.getUncertainty(), valuation.getStructureStatus(), valuation.getScenariosJson(),
                valuation.getCitationsJson(), valuation.getFullReportMd(), valuation.getSanitizedHtml(),
                valuation.getValuationMode(), valuation.getDataAsOf(), valuation.getEngineVersion(),
                valuation.getWatchlistStockId(), valuation.getBatchId(), valuation.getCreatedAt(),
                referenceBuy, referenceSell, tickRule);
    }

    private String renderValuationMarkdown(AiValuation valuation) {
        StringBuilder md = new StringBuilder();
        md.append("# ").append(cell(valuation.getStockName())).append(" AI 估值报告\n\n");
        md.append("> 本报告由 AI 估值结果生成，支持随时导出与回溯。\n\n");
        md.append("- 标的：").append(valuation.getMarket()).append(' ').append(valuation.getSecid()).append('\n');
        md.append("- 币种：").append(orDash(valuation.getCurrency())).append('\n');
        md.append("- 模式：").append(modeLabel(valuation.getValuationMode())).append('\n');
        md.append("- 结构状态：").append(structureLabel(valuation.getStructureStatus())).append('\n');
        md.append("- 数据时点：").append(valuation.getDataAsOf() == null ? "—" : valuation.getDataAsOf().toString())
                .append('\n');
        md.append("- 生成时间：")
                .append(valuation.getCreatedAt() == null ? "—" : MARKDOWN_TIME.format(valuation.getCreatedAt()))
                .append('\n');
        md.append("- 引擎版本：").append(orDash(valuation.getEngineVersion())).append("\n\n");

        md.append("## 加权现值\n\n");
        md.append(orDash(valuation.getCurrency())).append(' ')
                .append(valuation.getWeightedValue() == null ? "—" : valuation.getWeightedValue().toPlainString())
                .append("（不确定性 ").append(orDash(valuation.getUncertainty())).append("）\n\n");

        md.append("## 三情景\n\n");
        List<ScenarioRow> scenarios = readScenarios(valuation.getScenariosJson());
        if (scenarios.isEmpty()) {
            md.append("该估值未返回结构化三情景（可能为降级文本）。\n\n");
        } else {
            md.append("| 情景 | 数值 | 概率 | 依据 |\n| --- | --- | --- | --- |\n");
            for (ScenarioRow row : scenarios) {
                md.append("| ").append(cell(row.name()))
                        .append(" | ").append(cell(row.value()))
                        .append(" | ").append(cell(row.probability()))
                        .append(" | ").append(cell(ReportTextSanitizer.cleanSummary(row.rationale())))
                        .append(" |\n");
            }
            md.append('\n');
        }

        List<CitationRow> citations = readCitations(valuation.getCitationsJson());
        md.append("## 证据引用（").append(citations.size()).append(" 条）\n\n");
        if (citations.isEmpty()) {
            md.append("该估值未返回证据链。\n\n");
        } else {
            int index = 1;
            for (CitationRow row : citations) {
                md.append(index++).append(". ")
                        .append('[').append(orDash(ReportTextSanitizer.translateEnums(row.sourceType())))
                        .append(" / ").append(orDash(ReportTextSanitizer.translateEnums(row.trustLevel())))
                        .append(row.cited() ? " / 模型已引用" : "").append("] ")
                        .append(cell(row.title())).append(" — ").append(orDash(row.asOf())).append('\n');
                if (row.note() != null && !row.note().isBlank()) {
                    md.append("   - 引用说明：").append(cell(ReportTextSanitizer.cleanSummary(row.note()))).append('\n');
                }
                if (row.url() != null && !row.url().isBlank()) {
                    md.append("   - 链接：").append(row.url()).append('\n');
                }
            }
            md.append('\n');
        }
        String attribution = evidenceAttribution(valuation.getCitationsJson(), citations.size());
        if (attribution != null) {
            md.append(attribution).append("\n\n");
        }

        md.append("## Stage 1 纪要（原文）\n\n");
        String memo = valuation.getFullReportMd();
        md.append(memo == null || memo.isBlank()
                ? "该估值未保留 Stage 1 纪要。\n"
                : ReportTextSanitizer.exportMarkdown(memo.strip(), valuation.getCitationsJson()) + "\n");
        return md.toString();
    }

    private List<ScenarioRow> readScenarios(String scenariosJson) {
        JsonNode root = parseJson(scenariosJson);
        if (root == null) {
            return List.of();
        }
        JsonNode array = root.isArray() ? root : root.path("scenarios");
        if (!array.isArray()) {
            return List.of();
        }
        List<ScenarioRow> rows = new ArrayList<>();
        for (JsonNode node : array) {
            String name = text(node, "name");
            if (name == null) {
                continue;
            }
            rows.add(new ScenarioRow(name, text(node, "value"), text(node, "probability"),
                    text(node, "rationale")));
        }
        return rows;
    }

    private List<CitationRow> readCitations(String citationsJson) {
        JsonNode root = parseJson(citationsJson);
        if (root == null) {
            return List.of();
        }
        JsonNode items = root.isArray() ? root : root.path("items");
        if (!items.isArray()) {
            return List.of();
        }
        List<CitationRow> rows = new ArrayList<>();
        for (JsonNode node : items) {
            if (!node.isObject()) {
                continue;
            }
            rows.add(new CitationRow(text(node, "source_type"), text(node, "trust_level"),
                    text(node, "title"), text(node, "url"), text(node, "as_of"),
                    text(node, "chunk_uid"), text(node, "note"), node.path("cited").asBoolean(false)));
        }
        return rows;
    }

    /** 归因行与前端证据面板同源：候选 / 返回 / 耗时 / 错误 / 跳过，缺失即不写。 */
    private String evidenceAttribution(String citationsJson, int itemCount) {
        JsonNode root = parseJson(citationsJson);
        if (root == null || !root.isObject()) {
            return null;
        }
        JsonNode report = root.path("report");
        if (!report.isObject()) {
            return null;
        }
        StringBuilder line = new StringBuilder("归因：候选 ")
                .append(numberText(report, "candidates", report.path("total").asText(String.valueOf(itemCount))))
                .append(" 条，返回 ").append(numberText(report, "total", String.valueOf(itemCount))).append(" 条");
        if (report.hasNonNull("elapsedMs")) {
            line.append("，耗时 ").append(report.path("elapsedMs").asLong()).append(" ms");
        }
        if (report.path("degraded").asBoolean(false)) {
            line.append("；部分来源降级");
        }
        appendList(line, "；错误 ", report.path("errors"));
        appendList(line, "；跳过 ", report.path("skipped"));
        return line.toString();
    }

    private void appendList(StringBuilder line, String prefix, JsonNode node) {
        if (!node.isArray() || node.isEmpty()) {
            return;
        }
        List<String> values = new ArrayList<>();
        for (JsonNode entry : node) {
            String value = entry.asText("");
            if (!value.isBlank()) {
                values.add(value);
            }
        }
        if (!values.isEmpty()) {
            line.append(prefix).append(String.join("、", values));
        }
    }

    private String numberText(JsonNode node, String field, String fallback) {
        return node.hasNonNull(field) ? node.path(field).asText() : fallback;
    }

    private JsonNode parseJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            // H2 JSON columns wrap setString payloads as a JSON string scalar; unwrap once.
            if (node != null && node.isTextual()) {
                node = objectMapper.readTree(node.asText());
            }
            return node;
        } catch (Exception ex) {
            return null;
        }
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return text.isBlank() ? null : text;
    }

    /** Markdown 表格单元格：换行折叠为空格、竖线转义，避免模型文本破坏表格结构。 */
    private String cell(String value) {
        if (value == null || value.isBlank()) {
            return "—";
        }
        return value.replace("\\", "\\\\").replace("|", "\\|")
                .replaceAll("[\\r\\n]+", " ").strip();
    }

    private String orDash(String value) {
        return value == null || value.isBlank() ? "—" : value;
    }

    private String modeLabel(String mode) {
        if ("QUICK".equals(mode)) {
            return "快速";
        }
        return "COMPREHENSIVE".equals(mode) ? "全面" : orDash(mode);
    }

    private String structureLabel(String structureStatus) {
        if ("DEGRADED_TEXT_ONLY".equals(structureStatus)) {
            return "降级文本";
        }
        return "OK".equals(structureStatus) ? "结构化" : orDash(structureStatus);
    }

    private record ScenarioRow(String name, String value, String probability, String rationale) {
    }

    private record CitationRow(String sourceType, String trustLevel, String title, String url, String asOf,
                              String chunkUid, String note, boolean cited) {
    }

    private ResearchReport loadOwned(Long userId, Long reportId) {
        ResearchReport report = reportMapper.selectById(reportId);
        if (report == null || !userId.equals(report.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "研报不存在");
        }
        return report;
    }

    private void ensureRevisionOne(ResearchReport report) {
        if (report.getCurrentRevisionId() != null || revisionMapper.maxRevisionNo(report.getId()) > 0) {
            return;
        }
        String content = report.getReportMarkdown() == null ? "" : report.getReportMarkdown();
        ResearchReportRevision revision = insertRevision(report.getId(), 1, content,
                report.getCitationsJson(), null);
        report.setCurrentRevisionId(revision.getId());
        reportMapper.updateById(report);
    }

    private ResearchReportRevision insertRevision(Long reportId, int revisionNo, String content,
                                                  String citationsJson, String modelName) {
        ResearchReportRevision revision = new ResearchReportRevision();
        revision.setReportId(reportId);
        revision.setRevisionNo(revisionNo);
        revision.setContentMd(content);
        revision.setContentHash(sha256(content));
        revision.setCitationsJson(citationsJson);
        revision.setEngineVersion(engineVersion);
        revision.setModelName(modelName);
        revision.setCreatedAt(LocalDateTime.now());
        revisionMapper.insert(revision);
        return revision;
    }

    private ResearchLibraryItem toItem(ResearchReport report) {
        int revisionCount = revisionMapper.maxRevisionNo(report.getId());
        String fallbackMarket = "A_SHARE".equals(report.getMarket()) ? "A股 " : "港股 ";
        String secid = report.getSecid() == null ? "" : report.getSecid();
        int dot = secid.indexOf('.');
        String displayCode = dot >= 0 ? secid.substring(dot + 1) : secid;
        return new ResearchLibraryItem("R:" + report.getId(), report.getId(), null,
                report.getSourceType() == null ? "DEEP_RESEARCH" : report.getSourceType(),
                report.getTitle() == null || report.getTitle().isBlank()
                        ? fallbackMarket + displayCode + " 投研报告" : report.getTitle(),
                ReportTextSanitizer.cleanSummary(report.getSummary()), report.getMarket(), report.getSecid(),
                report.getStatus() == null ? "ACTIVE" : report.getStatus(),
                revisionCount == 0 ? null : revisionCount, revisionCount, false, report.getCreatedAt());
    }

    private ResearchLibraryItem toValuationItem(AiValuation valuation) {
        String summary = null;
        if (valuation.getWeightedValue() != null) {
            java.math.BigDecimal val = valuation.getWeightedValue();
            int digits = "HKD".equalsIgnoreCase(valuation.getCurrency())
                    && val.abs().compareTo(java.math.BigDecimal.ONE) < 0 ? 3 : 2;
            String pattern = digits == 3 ? "#,##0.000" : "#,##0.00";
            String formatted = new java.text.DecimalFormat(pattern).format(val.abs());
            String symbol = "CNY".equalsIgnoreCase(valuation.getCurrency()) ? "¥"
                    : "HKD".equalsIgnoreCase(valuation.getCurrency()) ? "HK$"
                    : "USD".equalsIgnoreCase(valuation.getCurrency()) ? "$"
                    : orDash(valuation.getCurrency()) + " ";
            String sign = val.signum() < 0 ? "-" : "";
            summary = "加权现值 " + sign + symbol + formatted;
        }
        return new ResearchLibraryItem("V:" + valuation.getId(), null, valuation.getId(), "VALUATION",
                valuation.getStockName() + " AI 估值报告", summary, valuation.getMarket(),
                valuation.getSecid(), "ACTIVE", null, null, true, valuation.getCreatedAt());
    }

    private RevisionView toRevisionView(ResearchReportRevision revision) {
        return new RevisionView(revision.getId(), revision.getReportId(), revision.getRevisionNo(),
                revision.getContentMd(), revision.getContentHash(), revision.getCitationsJson(),
                revision.getEngineVersion(), revision.getModelName(), revision.getCreatedAt());
    }

    private String requireContent(String content) {
        if (content == null || content.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "contentMd 不能为空");
        }
        if (content.length() > MAX_CONTENT_CHARS) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "contentMd 不得超过 200000 字");
        }
        return content;
    }

    private String normalize(String sourceType) {
        if (sourceType == null || sourceType.isBlank()) {
            return null;
        }
        return sourceType.trim().toUpperCase(Locale.ROOT);
    }

    private String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }

    private String sha256(String content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "内容指纹计算失败");
        }
    }

    /** Download payload: UTF-8 Markdown bytes plus a stable file name. */
    public record DownloadPayload(String filename, byte[] content) {
    }
}
