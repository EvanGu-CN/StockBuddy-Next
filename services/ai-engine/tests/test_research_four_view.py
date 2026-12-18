"""四视角团队研报：每个视角只引用命中自己关键词的证据，无证据则明确拒绝下结论。"""
from __future__ import annotations

import pytest

from agent.research_runner import ResearchRunner


class _Retriever:
    def __init__(self, hits):
        self._hits = hits

    def search(self, query, market, secid, top_k=8, user_id=None):
        return list(self._hits)


def _hit(chunk: str, content: str, page: int = 1) -> dict:
    return {"chunk_uid": chunk, "content": content, "page_no": page,
            "section_path": "经营情况", "market": "A_SHARE", "secid": "1.600519"}


def _task(method: str = "TEAM_FOUR_VIEW", evidence=None) -> dict:
    return {
        "subTaskId": "st-1",
        "batchId": "b-1",
        "userId": 7,
        "market": "A_SHARE",
        "secid": "1.600519",
        "stockName": "贵州茅台",
        "methodType": method,
        "question": "四视角评估贵州茅台",
        "evidence": evidence or [],
        "quoteSnapshot": {"last": "1500.00", "changePct": "1.20"},
        "deadlineEpochMs": 9999999999999,
    }


async def test_four_view_cites_only_matching_evidence():
    evidence = [
        _hit("c1", "2024 年营业收入同比增长 15.7%，净利润同比增长 19.2%"),
        _hit("c2", "公司涉及一起诉讼，尚未开庭，涉案金额未披露"),
    ]
    runner = ResearchRunner(_Retriever(evidence))

    event = await runner.run(_task(evidence=evidence))

    assert event["methodType"] == "TEAM_FOUR_VIEW"
    report = event["reportMarkdown"]
    assert "## 价值视角" in report
    assert "## 成长视角" in report
    assert "## 逆向视角" in report
    assert "## 风险视角" in report
    assert "## 综合结论" in report
    # 成长视角命中「同比/增长」，逆向视角命中「诉讼」
    growth_block = report.split("## 成长视角")[1].split("## 逆向视角")[0]
    assert "[c1]" in growth_block
    assert "[c2]" not in growth_block
    contrarian_block = report.split("## 逆向视角")[1].split("## 风险视角")[0]
    assert "[c2]" in contrarian_block


async def test_a_perspective_without_evidence_refuses_to_conclude():
    # 只命中「成长视角」的产能/订单关键词，其余三个视角都不该给出结论
    evidence = [_hit("c1", "2026 年新增产能投产，在手订单增长 20%")]
    runner = ResearchRunner(_Retriever(evidence))

    event = await runner.run(_task(evidence=evidence))

    report = event["reportMarkdown"]
    value_block = report.split("## 价值视角")[1].split("## 成长视角")[0]
    assert "证据不足" in value_block
    assert "不给出该视角结论" in value_block
    conclusion = report.split("## 综合结论")[1]
    assert "证据不足的视角：" in conclusion
    assert "价值视角" in conclusion


async def test_synthesis_lists_supported_and_missing_perspectives():
    evidence = [
        _hit("c1", "净利润与 ROE 保持稳定，分红比例提升"),
        _hit("c2", "监管问询函已回复，涉及关联交易"),
    ]
    runner = ResearchRunner(_Retriever(evidence))

    report = (await runner.run(_task(evidence=evidence)))["reportMarkdown"]

    conclusion = report.split("## 综合结论")[1]
    assert "有证据支撑的视角：" in conclusion
    assert "价值视角" in conclusion
    assert "风险视角" in conclusion


async def test_one_shot_deep_report_is_unchanged():
    evidence = [_hit("c1", "营业收入 1000 亿元")]
    runner = ResearchRunner(_Retriever(evidence))

    event = await runner.run(_task(method="COMPANY_DEEP", evidence=evidence))

    assert event["methodType"] == "COMPANY_DEEP"
    assert "## 研究计划" in event["reportMarkdown"]
    assert "## 综合结论" not in event["reportMarkdown"]


async def test_unknown_method_type_falls_back_to_company_deep():
    runner = ResearchRunner(_Retriever([_hit("c1", "营业收入 1000 亿元")]))

    event = await runner.run(_task(method="NOT_A_METHOD", evidence=[_hit("c1", "营业收入 1000 亿元")]))

    assert event["methodType"] == "COMPANY_DEEP"


async def test_four_view_uses_evidence_provider_without_none_page():
    from evidence.bundle import EvidenceBundle, EvidenceItem

    async def fake_evidence(_task):
        return EvidenceBundle(
            items=(EvidenceItem(
                chunk_uid="fund:2",
                source_type="FUNDAMENTALS",
                trust_level="FILED",
                title="财报快照",
                content="营业收入 1000 亿元，净利润 200 亿元，同比增长 12%",
                market="A_SHARE",
                secid="1.600519",
                as_of="2026-09-30",
            ),),
            report={"total": 1},
        )

    runner = ResearchRunner(_Retriever([]), evidence_provider=fake_evidence)
    event = await runner.run(_task(evidence=[]))

    assert event["status"] == "SUCCEEDED"
    assert "[fund:2]" in event["reportMarkdown"]
    assert "第None页" not in event["reportMarkdown"]
    assert "价值视角" in event["reportMarkdown"].split("## 综合结论")[1]
