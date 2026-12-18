"""H-05 holding-health runner: deterministic report, missing data and forbidden-output guard."""
from __future__ import annotations

from core.llm_client import LLMResponse
from agent.holding_health import HoldingHealthRunner

SNAPSHOT = {
    "generatedAt": "2026-12-04T10:00:00+08:00",
    "currencies": [
        {
            "currency": "CNY",
            "cash": "1000",
            "costValue": "1500",
            "marketValue": "2000",
            "quoteMissing": False,
            "holdings": [
                {
                    "stockName": "中国平安",
                    "market": "A_SHARE",
                    "secid": "1.601318",
                    "currency": "CNY",
                    "quantity": "100",
                    "averageCost": "10",
                    "costValue": "1000",
                    "price": "10.5",
                    "marketValue": "1050",
                    "buy1": "10",
                    "sell1": "13",
                    "distanceToBuy1Pct": "-4.76",
                    "distanceToSell1Pct": "23.81",
                },
                {
                    "stockName": "招商银行",
                    "market": "A_SHARE",
                    "secid": "1.600036",
                    "currency": "CNY",
                    "quantity": "100",
                    "averageCost": "9.5",
                    "costValue": "500",
                    "price": "9.5",
                    "marketValue": "950",
                    "buy1": "9.2",
                    "sell1": "12",
                    "distanceToBuy1Pct": "-3.16",
                    "distanceToSell1Pct": "26.32",
                },
            ],
        }
    ],
}


def task(snapshot=None):
    return {"jobId": "job-1", "jobType": "HOLDING_HEALTH", "userId": 1,
            "input": {"snapshot": snapshot or SNAPSHOT}}


async def test_report_contains_concentration_and_six_steps():
    runner = HoldingHealthRunner()
    events = []

    async def emit(event):
        events.append(event)

    result = await runner.run(task(), emit=emit)

    assert result["status"] == "DONE"
    assert result["progress"]["current"] == 6
    assert len(events) == 6
    assert [event["step"]["stepKey"] for event in events] == [
        "normalize", "concentration", "currency", "ladder", "discipline", "compose"
    ]
    report = result["result"]["reportMarkdown"]
    assert "持仓体检报告" in report
    assert "Top1" in report
    assert "币种暴露" in report
    assert "中国平安" in report
    # no invented target price anywhere in the report
    assert "目标价 10" not in report
    assert "buy_price" not in report


async def test_empty_snapshot_is_an_explicit_error():
    runner = HoldingHealthRunner()
    result = await runner.run({"jobId": "job-1", "input": {"snapshot": {"currencies": []}}})
    assert result["status"] == "ERROR"
    assert result["error"]["code"] == "EMPTY_SNAPSHOT"


async def test_missing_quote_is_reported_not_zero_filled():
    snapshot = {
        "generatedAt": "2026-12-04T10:00:00+08:00",
        "currencies": [{
            "currency": "CNY", "cash": "1000", "costValue": "1000",
            "marketValue": None, "quoteMissing": True,
            "holdings": [{"stockName": "中国平安", "price": None, "buy1": "10", "sell1": "13"}],
        }],
    }
    runner = HoldingHealthRunner()
    result = await runner.run(task(snapshot))
    assert result["status"] == "DONE"
    report = result["result"]["reportMarkdown"]
    assert "行情缺失" in report
    assert "市值不可用" in report


class ForbiddenLLM:
    async def chat(self, messages, **kwargs):
        return LLMResponse(content="建议目标价 10 元买入", prompt_tokens=10, completion_tokens=5,
                           model="fake")


class GoodLLM:
    async def chat(self, messages, **kwargs):
        return LLMResponse(content="组合集中度可控，建议按既定纪律复核档位。",
                           prompt_tokens=12, completion_tokens=6, model="fake")


async def test_forbidden_llm_narrative_is_discarded():
    runner = HoldingHealthRunner(ForbiddenLLM())
    result = await runner.run(task())
    assert "建议目标价 10 元买入" not in result["result"]["reportMarkdown"]
    assert result["usage"]["promptTokens"] == 0


async def test_good_llm_narrative_is_appended_with_usage():
    runner = HoldingHealthRunner(GoodLLM())
    result = await runner.run(task())
    assert "AI 解读" in result["result"]["reportMarkdown"]
    assert result["usage"] == {"promptTokens": 12, "completionTokens": 6}


async def test_narrative_explicitly_disables_thinking():
    captured: dict = {}

    class _CheckingLLM:
        async def chat(self, messages, **kwargs):
            captured.update(kwargs)
            return LLMResponse(content="稳健。", prompt_tokens=5, completion_tokens=3, model="fake")

    runner = HoldingHealthRunner(_CheckingLLM())
    await runner.run(task())

    assert captured.get("thinking") is False
    assert captured.get("disable_thinking") is True
    assert captured.get("max_tokens") == 600
