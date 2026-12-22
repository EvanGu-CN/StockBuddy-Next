"""O-05：时效性判断、规则重排与跨报告期冲突标注。"""
from __future__ import annotations

from datetime import date

from rag.freshness import (FRESH, RECENT, STALE, UNKNOWN, conflict_metrics_by_chunk,
                           detect_conflicts, freshness_state, parse_as_of)
from rag.hybrid_retriever import HybridRetriever
from rag.table_chunker import ParsedChunk


def _chunk(uid: str, content: str, page: int = 1) -> ParsedChunk:
    return ParsedChunk(uid, content, page, f"第{page}页", False, max(1, len(content) // 2))


def test_parse_as_of_supports_reported_period_formats():
    assert parse_as_of("2024-12-31") == date(2024, 12, 31)
    assert parse_as_of("2024/06/30") == date(2024, 6, 30)
    assert parse_as_of("20240630") == date(2024, 6, 30)
    assert parse_as_of("2024-06") == date(2024, 6, 30)
    assert parse_as_of("2024") == date(2024, 12, 31)
    assert parse_as_of("2024A") == date(2024, 12, 31)
    assert parse_as_of("2024H1") == date(2024, 6, 30)
    assert parse_as_of("2024Q3") == date(2024, 9, 30)
    assert parse_as_of("2024 年年度报告") == date(2024, 12, 31)
    assert parse_as_of("2024年中期报告") == date(2024, 6, 30)
    assert parse_as_of("2024年第一季度报告") == date(2024, 3, 31)
    assert parse_as_of("最新公告") is None
    assert parse_as_of(None) is None


def test_freshness_state_never_fills_missing_dates():
    now = date(2026, 12, 6)

    assert freshness_state("2026-06-30", now=now) == {
        "state": FRESH, "asOf": "2026-06-30", "ageDays": 159}
    recent = freshness_state("2025-06-30", now=now)
    assert recent["state"] == RECENT and recent["ageDays"] == 524
    stale = freshness_state("2024-06-30", now=now)
    assert stale["state"] == STALE and stale["ageDays"] == 889
    assert freshness_state(None, now=now) == {"state": UNKNOWN, "asOf": None, "ageDays": None}


def test_detect_conflicts_flags_same_metric_across_report_periods():
    items = [
        {"chunk_uid": "c2023", "content": "2023 年年度报告：营业收入 800 亿元，毛利率 30.5%。",
         "fiscal_period": "2023A", "as_of": "2023-12-31"},
        {"chunk_uid": "c2024", "content": "2024 年年度报告：营业收入 1000 亿元，毛利率 32.1%。",
         "fiscal_period": "2024A", "as_of": "2024-12-31"},
    ]

    conflicts = detect_conflicts(items)
    metrics = {conflict["metric"] for conflict in conflicts}

    assert metrics == {"营业收入", "毛利率"}
    revenue = next(conflict for conflict in conflicts if conflict["metric"] == "营业收入")
    assert {value["asOf"] for value in revenue["values"]} == {"2023-12-31", "2024-12-31"}
    assert conflict_metrics_by_chunk(conflicts)["c2023"] == ["营业收入", "毛利率"]


def test_detect_conflicts_ignores_equal_values_and_mixed_units():
    same_value = [
        {"chunk_uid": "a", "content": "2023 年报：营业收入 1000 亿元", "as_of": "2023-12-31"},
        {"chunk_uid": "b", "content": "2024 年报：营业收入 1000 亿元", "as_of": "2024-12-31"},
    ]
    mixed_unit = [
        {"chunk_uid": "c", "content": "2023 年报：营业收入 1000 亿元", "as_of": "2023-12-31"},
        {"chunk_uid": "d", "content": "2024 年报：营业收入 1000 亿港元", "as_of": "2024-12-31"},
    ]

    assert detect_conflicts(same_value) == []
    assert detect_conflicts(mixed_unit) == []


def test_detect_conflicts_ignores_small_rounding_and_dedupes_values():
    rounding = [
        {"chunk_uid": "a", "content": "营业收入 7281.34 亿元", "as_of": "2026-09-30"},
        {"chunk_uid": "b", "content": "营业收入 7281.3 亿元", "as_of": "2026-12-20"},
    ]
    assert detect_conflicts(rounding) == []

    repeated = [
        {"chunk_uid": "a", "content": "每股收益 5.55 元", "as_of": "2026-09-30"},
        {"chunk_uid": "b", "content": "每股收益 5.55 元", "as_of": "2026-10-29"},
        {"chunk_uid": "c", "content": "每股收益 8.64 元", "as_of": "2026-12-20"},
    ]
    conflicts = detect_conflicts(repeated)
    assert len(conflicts) == 1
    assert [v["value"] for v in conflicts[0]["values"]] == ["5.55 元", "8.64 元"]


def test_detect_conflicts_supports_english_announcements():
    """港股英文公告与 A 股中文年报共用同一套指标口径。"""
    items = [
        {"chunk_uid": "en2023", "as_of": "2023-12-31",
         "content": "China Ping An 2023 Annual Report: Revenue 800 CNY billion; Gross margin 30.5%."},
        {"chunk_uid": "en2024", "as_of": "2024-12-31",
         "content": "China Ping An 2024 Annual Report: Revenue 1000 CNY billion; Gross margin 32.1%."},
    ]

    conflicts = detect_conflicts(items)

    assert {conflict["metric"] for conflict in conflicts} == {"营业收入", "毛利率"}
    revenue = next(conflict for conflict in conflicts if conflict["metric"] == "营业收入")
    assert {value["value"] for value in revenue["values"]} == {
        "800 CNY billion", "1000 CNY billion"}


def test_rerank_prefers_official_fresh_filing_over_generic_chunk():
    retriever = HybridRetriever()
    retriever.upsert_chunks([_chunk("generic", "营业收入 1000 亿元，经营稳健。")],
                            market="A_SHARE", secid="1.600519", user_id=None)
    retriever.upsert_chunks([_chunk("official", "2025 年年度报告：营业收入 1000 亿元，经营稳健。")],
                            market="A_SHARE", secid="1.600519", user_id=None,
                            source_type="ANNUAL_REPORT", fiscal_period="2025-12-31")

    result = retriever.search_with_meta("营业收入 1000 亿元", "A_SHARE", "1.600519",
                                        top_k=5, now=date(2026, 2, 1))
    items = result["items"]

    assert [item["chunk_uid"] for item in items][0] == "official"
    assert items[0]["freshness"] == FRESH
    assert items[0]["source_type"] == "ANNUAL_REPORT"
    assert items[0]["rerank_score"] > items[1]["rerank_score"]
    assert any("官方披露" in reason for reason in items[0]["rerank_reasons"])
    assert items[1]["freshness"] == UNKNOWN
    assert set(items[0]["channels"]) <= {"dense", "sparse"}


def test_search_with_meta_reports_every_pipeline_stage():
    retriever = HybridRetriever()
    retriever.upsert_chunks([_chunk("a", "营业收入 1000 亿元，毛利率 30%。")],
                            market="A_SHARE", secid="1.600519", user_id=None,
                            source_type="ANNUAL_REPORT", fiscal_period="2025-12-31")
    retriever.upsert_chunks([_chunk("b", "经营情况讨论：营业收入保持增长。")],
                            market="A_SHARE", secid="1.600519", user_id=None)

    result = retriever.search_with_meta("营业收入 毛利率", "A_SHARE", "1.600519",
                                        top_k=5, now=date(2026, 2, 1))
    retrieval = result["retrieval"]

    assert retrieval["channels"]["dense"] >= 2
    assert retrieval["channels"]["sparse"] >= 2
    assert retrieval["channels"]["fused"] >= 2
    assert retrieval["channels"]["reranked"] == len(result["items"])
    assert retrieval["freshness"]["FRESH"] >= 1
    assert retrieval["freshness"]["UNKNOWN"] >= 1
    assert retrieval["topRerankScore"] >= retrieval["avgRerankScore"] > 0
    assert retrieval["poolSize"] >= retrieval["channels"]["reranked"]


def test_search_marks_conflicts_between_report_periods():
    retriever = HybridRetriever()
    retriever.upsert_chunks([_chunk("y2023", "2023 年年度报告：营业收入 800 亿元。")],
                            market="A_SHARE", secid="1.600519", user_id=None,
                            source_type="ANNUAL_REPORT", fiscal_period="2023-12-31")
    retriever.upsert_chunks([_chunk("y2024", "2024 年年度报告：营业收入 1000 亿元。")],
                            market="A_SHARE", secid="1.600519", user_id=None,
                            source_type="ANNUAL_REPORT", fiscal_period="2024-12-31")

    result = retriever.search_with_meta("营业收入", "A_SHARE", "1.600519", top_k=5)

    conflicts = result["retrieval"]["conflicts"]
    assert conflicts and conflicts[0]["metric"] == "营业收入"
    flagged = [item for item in result["items"] if item["conflict_metrics"] == ["营业收入"]]
    assert {item["chunk_uid"] for item in flagged} == {"y2023", "y2024"}


def test_search_keeps_backward_compatible_shape():
    retriever = HybridRetriever()
    retriever.upsert_chunks([_chunk("legacy", "营业收入 1000 亿元")],
                            market="A_SHARE", secid="1.600519", user_id=None)

    hits = retriever.search("营业收入", "A_SHARE", "1.600519")

    assert isinstance(hits, list) and hits
    assert {"chunk_uid", "content", "score", "page_no", "section_path",
            "is_table", "market", "secid"} <= set(hits[0])


def test_chinese_query_matches_english_and_chinese_chunks_via_bm25_sparse():
    retriever = HybridRetriever()
    retriever.upsert_chunks([
        _chunk("en-1", "Example Data: PingAn A-Share 2025 Annual Report Operating Revenue: 800.0 CNY billion, Gross Margin: 30.5%"),
        _chunk("zh-1", "2026 年中期报告：公司营业收入稳健增长，分红率保持稳定。"),
    ], market="A_SHARE", secid="1.601318", user_id=None,
        source_type="ANNUAL_REPORT", fiscal_period="2025-12-31")

    result = retriever.search_with_meta("营业收入与毛利率", "A_SHARE", "1.601318", top_k=5)
    assert result["retrieval"]["channels"]["sparse"] >= 2
    assert any("sparse" in item["channels"] for item in result["items"])


def test_example_chunks_and_cross_period_flow_metrics_do_not_trigger_conflicts():
    retriever = HybridRetriever()
    retriever.upsert_chunks([
        _chunk("demo-a", "Example Data: PingAn A-Share 2025 Annual Report Operating Revenue: 800.0 CNY billion, Gross Margin: 30.5%"),
    ], market="A_SHARE", secid="1.601318", user_id=None,
        source_type="ANNUAL_REPORT", fiscal_period="2025A")
    retriever.upsert_chunks([
        _chunk("demo-h1", "Example Data: PingAn A-Share 2026 Interim Report Operating Revenue: 420.0 CNY billion, Gross Margin: 31.2%"),
    ], market="A_SHARE", secid="1.601318", user_id=None,
        source_type="INTERIM_REPORT", fiscal_period="2026H1")
    demo_res = retriever.search_with_meta("营业收入 毛利率", "A_SHARE", "1.601318", top_k=5)
    assert demo_res["retrieval"]["conflicts"] == []

    real = HybridRetriever()
    real.upsert_chunks([
        _chunk("real-a", "2025年年度报告：营业收入 800 亿元。"),
    ], market="A_SHARE", secid="1.600519", user_id=None,
        source_type="ANNUAL_REPORT", fiscal_period="2025-12-31")
    real.upsert_chunks([
        _chunk("real-h1", "2026年中报：营业收入 420 亿元。"),
    ], market="A_SHARE", secid="1.600519", user_id=None,
        source_type="INTERIM_REPORT", fiscal_period="2026-06-30")
    real_res = real.search_with_meta("营业收入", "A_SHARE", "1.600519", top_k=5)
    assert real_res["retrieval"]["conflicts"] == []
