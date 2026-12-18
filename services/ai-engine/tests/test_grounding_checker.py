"""Grounding checker measures citation coverage and key-number deviation."""
from rag.grounding_checker import check_grounding, extract_citations


def test_extract_citations_is_unique_and_ordered():
    markdown = "结论 A [doc-p1-c0]，结论 B [doc-p2-t1]，再次引用 [doc-p1-c0]"
    assert extract_citations(markdown) == ["doc-p1-c0", "doc-p2-t1"]


def test_citation_coverage_is_ratio_of_evidence_referenced():
    result = check_grounding(
        "营业收入见 [a-1]，毛利率见 [a-2]",
        ["a-1", "a-2", "a-3"],
    )
    assert result.citation_coverage == round(2 / 3, 4)
    assert result.missing_citations == ["a-3"]
    assert result.numeric_mismatch == 0


def test_numbers_within_tolerance_are_not_mismatches():
    result = check_grounding(
        "- 营业收入：1000\n- 毛利率：91.2",
        ["a-1"],
        facts={"营业收入": "1000.5", "毛利率": "91.2"},
    )
    assert result.numeric_mismatch == 0


def test_key_number_deviation_is_counted():
    result = check_grounding(
        "- 营业收入：1000\n- 净利润：200",
        ["a-1"],
        facts={"营业收入": "2000", "净利润": "200"},
    )
    assert result.numeric_mismatch == 1
    assert result.mismatches[0]["label"] == "营业收入"


def test_unknown_citation_does_not_inflate_coverage():
    result = check_grounding("伪造引用 [ghost-1]", ["a-1"])
    assert result.citation_coverage == 0.0
    assert result.missing_citations == ["a-1"]
