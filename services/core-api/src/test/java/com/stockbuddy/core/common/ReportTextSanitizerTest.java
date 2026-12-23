package com.stockbuddy.core.common;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ReportTextSanitizerTest {

    @Test
    void cleanSummaryRemovesInternalMarkersAndTranslatesEnums() {
        String raw = "总市值9721.99亿元 [quote:87fbfc496d1f0c274a06]，盈利与股东回报同步改善 [fund:b6e8dd91ec20bb6dd6e7]（FUNDAMENTALS）。";
        String cleaned = ReportTextSanitizer.cleanSummary(raw);

        assertThat(cleaned).doesNotContain("quote:");
        assertThat(cleaned).doesNotContain("fund:");
        assertThat(cleaned).doesNotContain("87fbfc496d1f0c274a06");
        assertThat(cleaned).doesNotContain("FUNDAMENTALS");
        assertThat(cleaned).contains("财报数据");
        assertThat(cleaned).contains("总市值9721.99亿元");
    }

    @Test
    void exportMarkdownMapsKnownUidsToNumbersAndHidesUnknownHashes() {
        String citations = "[{\"chunk_uid\":\"fund:A_SHARE:1.601318:2026-09-30\"},"
                + "{\"chunk_uid\":\"quote:A_SHARE:1.601318:2026-12-20\"}]";
        String markdown = "## 核心结论\n营收 7,002.81 亿 [fund:A_SHARE:1.601318:2026-09-30]"
                + " 与行情 [quote:A_SHARE:1.601318:2026-12-20]，杂项 [deadbeefdeadbeefdeadbeef]。\n\n"
                + "## 证据与引用\n- 3（FUNDAMENTALS，2026-09-30）\n";

        String exported = ReportTextSanitizer.exportMarkdown(markdown, citations);

        assertThat(exported).contains("[1]").contains("[2]");
        assertThat(exported).doesNotContain("fund:");
        assertThat(exported).doesNotContain("quote:");
        assertThat(exported).doesNotContain("deadbeefdeadbeefdeadbeef");
        assertThat(exported).doesNotContain("FUNDAMENTALS");
        assertThat(exported).contains("财报数据");
    }

    @Test
    void cleanSummaryDropsTruncatedCitationMarkerLeftByHistoricalTruncation() {
        String raw = "营收同比增长 6.45%，盈利与股东回报同步改善 [fund:b6e8";

        String cleaned = ReportTextSanitizer.cleanSummary(raw);

        assertThat(cleaned).isEqualTo("营收同比增长 6.45%，盈利与股东回报同步改善");
        assertThat(cleaned).doesNotContain("[fund");
        assertThat(cleaned).doesNotContain("b6e8");
    }

    @Test
    void translateEnumsHandlesUncertaintyWithWeiOrShiVariants() {
        assertThat(ReportTextSanitizer.translateEnums("综合判断不确定性为MEDIUM：近两年财报齐备"))
                .isEqualTo("综合判断不确定性为中：近两年财报齐备");
        assertThat(ReportTextSanitizer.translateEnums("不确定性是HIGH"))
                .isEqualTo("不确定性是高");
        assertThat(ReportTextSanitizer.translateEnums("不确定性 LOW"))
                .isEqualTo("不确定性：低");
    }

    @Test
    void citationIndexFollowsDocumentOrder() {
        String citations = "[{\"chunk_uid\":\"a\"},{\"chunk_uid\":\"b\"},{\"chunk_uid\":\"a\"}]";
        assertThat(ReportTextSanitizer.citationIndex(citations))
                .containsEntry("a", 1)
                .containsEntry("b", 2)
                .hasSize(2);
    }

    @Test
    void exportMarkdownMapsWrappedChunkUidSuffixAndRemovesUnknownWrappedMarkers() {
        String citations = "[{\"chunk_uid\":\"fund:158691908efe373f7138\"}]";
        String markdown = "2025 年归母净利 722.01 亿元 [chunk_uid:158691908efe373f7138]，"
                + "未知引用 [chunk_uid:deadbeef1234567890ab]。";

        String exported = ReportTextSanitizer.exportMarkdown(markdown, citations);

        assertThat(exported).contains("[1]");
        assertThat(exported).doesNotContain("chunk_uid");
        assertThat(exported).doesNotContain("158691908efe373f7138");
        assertThat(exported).doesNotContain("deadbeef1234567890ab");
    }

    @Test
    void cleanSummaryRemovesWrappedAndTruncatedChunkUidMarkers() {
        String raw = "盈利中枢抬升 [chunk_uid:158691908efe373f7138]，现金流走弱 [chunk_uid:15869";

        String cleaned = ReportTextSanitizer.cleanSummary(raw);

        assertThat(cleaned).isEqualTo("盈利中枢抬升，现金流走弱");
        assertThat(cleaned).doesNotContain("chunk_uid");
    }

    @Test
    void cleanSummaryAndExportHandleFinancialDetailsAndSegmentBreakdownMarkers() {
        String raw = "三表明细 [findet:abc1234567890def1234]（FINANCIAL_DETAILS）"
                + "与主营构成 [seg:def1234567890abc1234]（SEGMENT_BREAKDOWN）。";
        String cleaned = ReportTextSanitizer.cleanSummary(raw);

        assertThat(cleaned).doesNotContain("findet:");
        assertThat(cleaned).doesNotContain("seg:");
        assertThat(cleaned).doesNotContain("FINANCIAL_DETAILS");
        assertThat(cleaned).doesNotContain("SEGMENT_BREAKDOWN");
        assertThat(cleaned).contains("三表明细").contains("主营构成");

        String citations = "[{\"chunk_uid\":\"findet:abc1234567890def1234\"},"
                + "{\"chunk_uid\":\"seg:def1234567890abc1234\"}]";
        String exported = ReportTextSanitizer.exportMarkdown(raw, citations);
        assertThat(exported).contains("[1]").contains("[2]");
        assertThat(exported).doesNotContain("findet:").doesNotContain("seg:");
    }
}
