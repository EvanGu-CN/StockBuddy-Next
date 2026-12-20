"""Research runner produces grounded reports under strict tool/deadline budgets."""
import pytest

from agent.research_runner import ResearchRunner


class FakeRetriever:
    def search(self, query, market, secid, top_k=8, user_id=None):
        return [
            {"chunk_uid": "a-1", "content": "2024 年营业收入 1000 亿元", "page_no": 12,
             "section_path": "第三节 管理层讨论与分析", "market": market, "secid": secid},
            {"chunk_uid": "a-2", "content": "毛利率 91.2%", "page_no": 13,
             "section_path": "第三节 管理层讨论与分析", "market": market, "secid": secid},
        ]


def _task(**overrides):
    task = {
        "subTaskId": "st-1",
        "batchId": "batch-1",
        "userId": 1,
        "market": "A_SHARE",
        "secid": "1.600519",
        "stockName": "贵州茅台",
        "methodType": "COMPANY_DEEP",
        "question": "贵州茅台当前估值是否合理",
        "calculations": ["1000/4"],
        "quoteSnapshot": {"latestPrice": "1500.00", "currency": "CNY"},
        "facts": {"营业收入": "1000", "毛利率": "91.2"},
    }
    task.update(overrides)
    return task


@pytest.mark.asyncio
async def test_runner_builds_grounded_report_with_chunk_citations():
    runner = ResearchRunner(FakeRetriever())

    event = await runner.run(_task())

    assert event["status"] == "SUCCEEDED"
    assert event["batchType"] == "RESEARCH"
    assert "[a-1]" in event["reportMarkdown"]
    assert "[a-2]" in event["reportMarkdown"]
    assert event["groundingScore"] == 100.0
    assert event["numericMismatch"] == 0
    assert event["toolStepsUsed"] == 5
    assert len(event["citations"]) == 2


@pytest.mark.asyncio
async def test_runner_truncates_when_step_budget_is_exhausted():
    runner = ResearchRunner(FakeRetriever(), max_tool_steps=2)

    event = await runner.run(_task())

    assert event["status"] == "PARTIAL_DEGRADED"
    assert event["errorCode"] == "STEP_BUDGET_EXCEEDED"
    assert event["toolStepsUsed"] == 2
    assert event["reportMarkdown"]


@pytest.mark.asyncio
async def test_runner_stops_when_deadline_already_passed():
    runner = ResearchRunner(FakeRetriever())

    event = await runner.run(_task(deadlineEpochMs=1))

    assert event["status"] == "PARTIAL_DEGRADED"
    assert event["errorCode"] == "DEADLINE_EXCEEDED"
    assert event["toolStepsUsed"] == 0


@pytest.mark.asyncio
async def test_runner_reports_cancelled_batch():
    runner = ResearchRunner(FakeRetriever())

    async def cancel_check(_batch_id: str) -> bool:
        return True

    event = await runner.run(_task(), cancel_check=cancel_check)

    assert event["status"] == "CANCELLED"
    assert event["errorCode"] == "TASK_CANCELLED"


@pytest.mark.asyncio
async def test_runner_flags_numeric_mismatch():
    runner = ResearchRunner(FakeRetriever())

    event = await runner.run(_task(facts={"营业收入": "2000"}))

    assert event["status"] == "SUCCEEDED"
    assert event["numericMismatch"] == 1


@pytest.mark.asyncio
async def test_runner_degrades_without_evidence():
    empty = ResearchRunner(FakeRetriever())
    empty._retriever = type("Empty", (), {"search": lambda *args, **kwargs: []})()
    event = await empty.run(_task())

    assert event["status"] == "PARTIAL_DEGRADED"
    assert event["errorCode"] == "EVIDENCE_INSUFFICIENT"


@pytest.mark.asyncio
async def test_runner_falls_back_to_evidence_provider_and_async_providers():
    from evidence.bundle import EvidenceBundle, EvidenceItem

    async def fake_evidence(_task):
        return EvidenceBundle(
            items=(EvidenceItem(
                chunk_uid="fund:1",
                source_type="FUNDAMENTALS",
                trust_level="FILED",
                title="中国平安 财报快照",
                content="2026Q3 营业收入 7281 亿元，ROE 9.4%",
                market="A_SHARE",
                secid="1.600519",
                as_of="2026-09-30",
            ),),
            report={"total": 1},
        )

    async def fake_disclosures(_m, _s):
        return [{"title": "三季报公告", "url": "https://example.com/q3"}]

    async def fake_quote(_m, _s):
        return {"last": "53.63", "currency": "CNY"}

    empty_retriever = type("Empty", (), {"search": lambda *args, **kwargs: []})()
    runner = ResearchRunner(
        empty_retriever,
        disclosure_provider=fake_disclosures,
        quote_provider=fake_quote,
        evidence_provider=fake_evidence,
    )

    event = await runner.run(_task(quoteSnapshot=None, facts={"营业收入": "7281"}))

    assert event["status"] == "SUCCEEDED"
    assert "[fund:1]" in event["reportMarkdown"]
    assert "第None页" not in event["reportMarkdown"]
    assert "三季报公告" in event["reportMarkdown"]
    assert "53.63" in event["reportMarkdown"]


@pytest.mark.asyncio
async def test_company_deep_synthesizes_real_report_when_llm_provided():
    from core.llm_client import LLMResponse

    class FakeLLM:
        def __init__(self):
            self.calls = []

        async def chat(self, messages, **kwargs):
            self.calls.append((messages, kwargs))
            return LLMResponse(
                content=(
                    "## 核心结论\n\n贵州茅台核心经营稳健 [a-1]。\n\n"
                    "## 财务与经营表现\n\n营业收入 1000 亿元，毛利率 91.2% [a-2]。\n\n"
                    "## 竞争壁垒与驱动因素\n\n品牌护城河深厚 [a-1]。\n\n"
                    "## 关键风险与证据缺口\n\n缺最新批价跟踪样本。\n\n"
                    "## 证据与引用\n\n- [a-1]\n- [a-2]"
                ),
                prompt_tokens=620,
                completion_tokens=280,
                model="deepseek-test",
            )

    fake_llm = FakeLLM()
    runner = ResearchRunner(FakeRetriever(), llm=fake_llm)
    event = await runner.run(_task(methodType="COMPANY_DEEP"))

    assert event["status"] == "SUCCEEDED"
    assert len(fake_llm.calls) == 1
    assert event["promptTokens"] == 620
    assert event["completionTokens"] == 280
    assert event["modelUsed"] == "deepseek-test"
    assert "## 核心结论" in event["reportMarkdown"]
    assert "生成带 [chunk_uid] 引用的结论" not in event["reportMarkdown"]
    assert event["groundingScore"] == 100.0
