package com.stockbuddy.core.common;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 研报/估值文本主视图清洗（P1-06）：移除内部引用标记与英文证据枚举，
 * 仅用于摘要、展示与导出；原始版本 Markdown 保持不变以维持历史不可变性。
 */
public final class ReportTextSanitizer {

    private static final Pattern MARKER = Pattern.compile(
            "\\[(?:(?i:chunk_uid|chunkUid|uid)\\s*[:=]\\s*[^\\]\\s]+"
                    + "|(?:quote|fund|findet|seg|doc|rag|web|fx|ann|div|valhist|fetched|task):[^\\]\\s]+"
                    + "|(?:c|demo)-[A-Za-z0-9_.:-]+"
                    + "|[0-9a-fA-F]{12,}(?:-p\\d+-[ct]\\d+)?"
                    + "|[A-Za-z0-9_.:-]+-p\\d+-[ct]\\d+)\\]");

    private static final Pattern WRAPPER_PREFIX = Pattern.compile(
            "^(?i:chunk_uid|chunkUid|uid)\\s*[:=]\\s*");

    private static final Map<String, String> ENUM_LABELS = enumLabels();

    /**
     * 历史摘要在引用标记中间被截断时会留下没有右括号的半截标记（如 {@code [fund:b6e8}），
     * 这里在展示前统一清除，避免列表/抽屉出现半个内部 ID（P1-06）。
     */
    private static final Pattern DANGLING_MARKER = Pattern.compile(
            "\\[(?:(?i:chunk_uid|chunkUid|uid)\\s*[:=]\\s*[^\\]\\s]*|(?:quote|fund|findet|seg|doc|rag|web|fx|ann|div|valhist|fetched|task):[^\\]\\s]*)$");

    private static final Pattern ENUM_RE = Pattern.compile(
            "\\b(" + String.join("|", ENUM_LABELS.keySet()) + ")\\b");

    private static final Pattern SPACE_BEFORE_PUNCT = Pattern.compile("\\s+([，。；：、）])");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s{2,}");
    private static final Pattern CITATION_UID_FIELD = Pattern.compile(
            "\"(?:chunk_uid|chunkUid)\"\\s*:\\s*\"([^\"]+)\"");

    private ReportTextSanitizer() {
    }

    private static Map<String, String> enumLabels() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("FUNDAMENTALS", "财报数据");
        labels.put("FINANCIAL_DETAILS", "三表明细");
        labels.put("SEGMENT_BREAKDOWN", "主营构成");
        labels.put("EXTERNAL_WEB", "联网资料");
        labels.put("ANNOUNCEMENT", "公告");
        labels.put("DIVIDEND", "分红记录");
        labels.put("VALUATION_HISTORY", "历史估值");
        labels.put("QUOTE", "实时行情");
        labels.put("RAG", "资料库");
        labels.put("TASK", "任务资料");
        labels.put("FX", "汇率");
        labels.put("OFFICIAL_DISCLOSURE", "官方披露");
        labels.put("FILED_FACT", "官方披露");
        labels.put("FILED", "官方披露");
        labels.put("USER_DOC", "内部资料");
        labels.put("EXTERNAL_UNVERIFIED", "待核实");
        labels.put("UNVERIFIED", "待核实");
        labels.put("EXTERNAL", "联网资料");
        return labels;
    }

    /** 摘要清洗：去掉内部引用标记，英文枚举转中文，折叠多余空白。 */
    public static String cleanSummary(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String cleaned = MARKER.matcher(text).replaceAll("");
        cleaned = DANGLING_MARKER.matcher(cleaned).replaceAll("");
        cleaned = translateEnums(cleaned);
        cleaned = SPACE_BEFORE_PUNCT.matcher(cleaned).replaceAll("$1");
        cleaned = MULTI_SPACE.matcher(cleaned).replaceAll(" ");
        return cleaned.trim();
    }

    private static final Pattern UNCERTAINTY_RE = Pattern.compile(
            "不确定性(\\s*[：:]\\s*|\\s*[为是]\\s*|\\s*)(LOW|MEDIUM|HIGH|VERY_HIGH)\\b");
    private static final Pattern SCENARIO_RE = Pattern.compile("\\b(bear|base|bull)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PERIOD_RE = Pattern.compile("\\b(Q1|Q2|Q3|H1|H2|FY)\\b");

    public static String translateEnums(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        Matcher uncertainty = UNCERTAINTY_RE.matcher(text);
        StringBuilder withUncertainty = new StringBuilder(text.length());
        while (uncertainty.find()) {
            String level = switch (uncertainty.group(2)) {
                case "LOW" -> "低";
                case "MEDIUM" -> "中";
                case "HIGH" -> "高";
                default -> "极高";
            };
            String connector = uncertainty.group(1);
            String prefix = connector.contains("为") ? "为" : connector.contains("是") ? "是" : "：";
            uncertainty.appendReplacement(withUncertainty,
                    Matcher.quoteReplacement("不确定性" + prefix + level));
        }
        uncertainty.appendTail(withUncertainty);
        Matcher scenario = SCENARIO_RE.matcher(withUncertainty.toString());
        StringBuilder withScenario = new StringBuilder();
        while (scenario.find()) {
            String label = switch (scenario.group(1).toUpperCase()) {
                case "BEAR" -> "悲观";
                case "BASE" -> "中性";
                default -> "乐观";
            };
            scenario.appendReplacement(withScenario, Matcher.quoteReplacement(label));
        }
        scenario.appendTail(withScenario);
        Matcher period = PERIOD_RE.matcher(withScenario.toString());
        StringBuilder withPeriod = new StringBuilder();
        while (period.find()) {
            String label = switch (period.group(1)) {
                case "Q1" -> "一季报";
                case "Q2", "H1" -> "中报";
                case "Q3" -> "三季报";
                case "H2" -> "下半年";
                default -> "年报";
            };
            period.appendReplacement(withPeriod, Matcher.quoteReplacement(label));
        }
        period.appendTail(withPeriod);
        Matcher matcher = ENUM_RE.matcher(withPeriod.toString());
        StringBuilder out = new StringBuilder(withPeriod.length());
        while (matcher.find()) {
            String label = ENUM_LABELS.get(matcher.group(1));
            matcher.appendReplacement(out, Matcher.quoteReplacement(label == null ? matcher.group(1) : label));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /**
     * 下载 Markdown 清洗：已知 chunk_uid 映射为引用序号 [n]，未知内部标记移除，
     * 英文枚举转中文，保证导出与页面展示口径一致。
     */
    public static String exportMarkdown(String markdown, String citationsJson) {
        if (markdown == null) {
            return null;
        }
        Map<String, Integer> indexByUid = citationIndex(citationsJson);
        Map<String, Integer> indexBySuffix = uniqueSuffixIndex(indexByUid);
        Matcher matcher = MARKER.matcher(markdown);
        StringBuilder out = new StringBuilder(markdown.length());
        while (matcher.find()) {
            String token = matcher.group();
            String rawUid = token.substring(1, token.length() - 1).trim();
            Integer index = indexByUid.get(rawUid);
            if (index == null) {
                String unwrapped = WRAPPER_PREFIX.matcher(rawUid).replaceFirst("").trim();
                index = indexByUid.get(unwrapped);
                if (index == null) {
                    index = indexBySuffix.get(unwrapped.toLowerCase(Locale.ROOT));
                }
            }
            String replacement = index == null ? "" : "[" + index + "]";
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        String cleaned = translateEnums(out.toString());
        return SPACE_BEFORE_PUNCT.matcher(cleaned).replaceAll("$1");
    }

    private static Map<String, Integer> uniqueSuffixIndex(Map<String, Integer> indexByUid) {
        Map<String, Integer> counts = new HashMap<>();
        Map<String, Integer> candidate = new HashMap<>();
        for (Map.Entry<String, Integer> entry : indexByUid.entrySet()) {
            String uid = entry.getKey();
            int colon = uid.indexOf(':');
            if (colon > 0) {
                String suffix = uid.substring(colon + 1).toLowerCase(Locale.ROOT);
                if (suffix.length() >= 8) {
                    counts.merge(suffix, 1, Integer::sum);
                    candidate.put(suffix, entry.getValue());
                }
            }
        }
        Map<String, Integer> unique = new HashMap<>();
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() == 1) {
                unique.put(entry.getKey(), candidate.get(entry.getKey()));
            }
        }
        return unique;
    }

    public static Map<String, Integer> citationIndex(String citationsJson) {
        Map<String, Integer> result = new LinkedHashMap<>();
        if (citationsJson == null || citationsJson.isBlank()) {
            return result;
        }
        Matcher matcher = CITATION_UID_FIELD.matcher(citationsJson);
        int index = 1;
        while (matcher.find()) {
            String uid = matcher.group(1);
            if (!result.containsKey(uid)) {
                result.put(uid, index++);
            }
        }
        return result;
    }
}
