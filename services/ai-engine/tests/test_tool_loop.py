"""O-01 有界 tool loop 单测：轮数/调用数/token 预算/白名单/trace 与 runner 接线。"""
from __future__ import annotations

import json

import pytest

from core.llm_client import LLMResponse
from evidence.bundle import TRUST_FILED, TRUST_USER_DOC, EvidenceItem
from evidence.providers import EvidenceOutcome
from evidence.tool_loop import EvidenceToolLoop
from evidence.tools import EvidenceToolbox, ToolBlockedError, ToolError
from valuation.runner import TwoStageValuationRunner

TASK = {
    "subTaskId": "st-tool",
    "batchId": "batch-tool",
    "userId": 9,
    "market": "A_SHARE",
    "secid": "1.600519",
    "stockName": "贵州茅台",
    "aiSource": "SITE",
    "valuationMode": "COMPREHENSIVE",
    "evidenceMode": "AGENT",
}

VALID_VALUATION = {
    "company": "贵州茅台",
    "currency": "CNY",
    "data_as_of": "2025-12-31",
    "scenarios": [
        {"name": "bear", "value": 1200, "probability": 25, "rationale": "需求下滑"},
        {"name": "base", "value": 1500, "probability": 50, "rationale": "稳健增长"},
        {"name": "bull", "value": 1800, "probability": 25, "rationale": "提价超预期"},
    ],
    "uncertainty": "MEDIUM",
    "citations": [{"chunk_uid": "tool-1", "note": "工具证据"}],
}


def _item(uid: str, source: str = "FUNDAMENTALS", trust: str = TRUST_FILED) -> EvidenceItem:
    return EvidenceItem(chunk_uid=uid, source_type=source, trust_level=trust,
                        title=uid, content=f"{uid} 内容", market="A_SHARE", secid="1.600519")


def _tool_call(name: str, args: dict | None = None, call_id: str = "") -> dict:
    return {
        "id": call_id or f"call-{name}",
        "type": "function",
        "function": {"name": name, "arguments": json.dumps(args or {}, ensure_ascii=False)},
    }


def _tool_response(calls: list[dict], prompt: int = 100, completion: int = 20) -> LLMResponse:
    return LLMResponse(content="", prompt_tokens=prompt, completion_tokens=completion,
                       tool_calls=calls, finish_reason="tool_calls")


def _response(content: str, prompt: int = 100, completion: int = 50) -> LLMResponse:
    return LLMResponse(content=content, prompt_tokens=prompt, completion_tokens=completion,
                       model="test-model")


class ScriptedLLM:
    def __init__(self, responses: list[LLMResponse]):
        self.responses = list(responses)
        self.calls: list[dict] = []

    async def chat(self, messages, **kwargs):
        self.calls.append({"messages": messages, **kwargs})
        if not self.responses:
            raise AssertionError("unexpected extra LLM call")
        return self.responses.pop(0)


class FakeToolbox:
    """Loop-level stub: dispatch returns deterministic items, unknown tools fail."""

    def __init__(self, results: dict | None = None):
        self.calls: list[dict] = []
        self._results = results or {}

    def specs(self):
        return [{"type": "function", "function": {"name": name}} for name in
                ("financial_snapshot", "rag_search", "web_search", "fetch_url")]

    async def dispatch(self, name, task, args):
        self.calls.append({"name": name, "args": args})
        if name not in {"financial_snapshot", "rag_search", "web_search", "fetch_url"}:
            raise ToolError(f"unknown tool: {name}")
        if name in self._results:
            return self._results[name]
        return [_item(f"{name}-{len(self.calls)}", "RAG", TRUST_USER_DOC)], {"hits": 1}


async def test_tool_loop_records_trace_and_feeds_results_back():
    toolbox = FakeToolbox()
    llm = ScriptedLLM([
        _tool_response([_tool_call("financial_snapshot"), _tool_call("rag_search", {"query": "营业收入"})]),
        _tool_response([_tool_call("web_search", {"query": "贵州茅台 600519 公告"})]),
        _response("取证完成", 50, 10),
    ])
    loop = EvidenceToolLoop(toolbox, max_rounds=3, max_tool_calls=8, token_budget=6000)

    bundle = await loop.gather(TASK, llm)
    trace = bundle.report["toolTrace"]

    assert len(bundle.items) == 3
    assert trace["mode"] == "AGENT"
    assert trace["rounds"] == 3
    assert trace["toolCalls"] == 3
    assert trace["stoppedBy"] == "no_tool_call"
    assert [step["tool"] for step in trace["steps"]] == [
        "financial_snapshot", "rag_search", "web_search",
    ]
    assert [step["round"] for step in trace["steps"]] == [1, 1, 2]
    assert all(isinstance(step["elapsedMs"], int) for step in trace["steps"])
    assert trace["steps"][1]["query"] == "营业收入"
    assert bundle.report["tokens"] == {"promptTokens": 250, "completionTokens": 50}
    # 第二次模型调用必须看到上一轮的工具结果（role=tool），否则模型无法自主体停
    second_messages = llm.calls[1]["messages"]
    assert second_messages[-2]["role"] == "assistant"
    assert second_messages[-2]["tool_calls"]
    assert any(message["role"] == "tool" for message in second_messages)
    assert llm.calls[0]["tools"][0]["function"]["name"] == "financial_snapshot"


async def test_tool_loop_stops_at_max_rounds():
    toolbox = FakeToolbox()
    llm = ScriptedLLM([_tool_response([_tool_call("financial_snapshot")]) for _ in range(5)])
    loop = EvidenceToolLoop(toolbox, max_rounds=2, max_tool_calls=8)

    bundle = await loop.gather(TASK, llm)
    trace = bundle.report["toolTrace"]

    assert trace["rounds"] == 2
    assert trace["toolCalls"] == 2
    assert trace["stoppedBy"] == "max_rounds"
    assert len(llm.calls) == 2


async def test_tool_loop_stops_at_tool_call_limit():
    toolbox = FakeToolbox()
    llm = ScriptedLLM([
        _tool_response([_tool_call("financial_snapshot"), _tool_call("rag_search", {"query": "x"})]),
    ])
    loop = EvidenceToolLoop(toolbox, max_rounds=3, max_tool_calls=1)

    bundle = await loop.gather(TASK, llm)
    trace = bundle.report["toolTrace"]

    assert trace["toolCalls"] == 1
    assert trace["stoppedBy"] == "tool_call_limit"
    assert len(toolbox.calls) == 1


async def test_tool_loop_stops_at_token_budget():
    toolbox = FakeToolbox()
    llm = ScriptedLLM([
        _tool_response([_tool_call("financial_snapshot")], prompt=5000, completion=1500),
    ])
    loop = EvidenceToolLoop(toolbox, max_rounds=3, max_tool_calls=8, token_budget=6000)

    bundle = await loop.gather(TASK, llm)
    trace = bundle.report["toolTrace"]

    assert trace["rounds"] == 1
    assert trace["tokensUsed"] == 6500
    assert trace["stoppedBy"] == "token_budget"


async def test_tool_loop_degrades_on_llm_error_without_raising():
    class BoomLLM:
        async def chat(self, messages, **kwargs):
            raise RuntimeError("upstream down")

    loop = EvidenceToolLoop(FakeToolbox(), max_rounds=3)

    bundle = await loop.gather(TASK, BoomLLM())

    assert bundle.items == ()
    assert bundle.report["degraded"] is True
    assert bundle.report["toolTrace"]["stoppedBy"] == "llm_error"
    assert "llm:RuntimeError" in bundle.report["errors"]


async def test_tool_loop_marks_unknown_tool_and_bad_arguments_as_errors():
    toolbox = FakeToolbox()
    llm = ScriptedLLM([
        LLMResponse(content="", prompt_tokens=10, completion_tokens=5, tool_calls=[
            _tool_call("rm_rf", call_id="c1"),
            {"id": "c2", "type": "function",
             "function": {"name": "rag_search", "arguments": "not-json"}},
        ]),
        _response("取证完成"),
    ])
    loop = EvidenceToolLoop(toolbox, max_rounds=3)

    bundle = await loop.gather(TASK, llm)
    steps = bundle.report["toolTrace"]["steps"]

    assert steps[0]["status"] == "ERROR"
    assert "unknown tool" in steps[0]["error"]
    assert steps[1]["status"] == "ERROR"
    assert "bad_arguments" in steps[1]["error"]
    assert bundle.report["degraded"] is True
    assert any("bad_arguments" in entry for entry in bundle.report["errors"])


async def test_toolbox_rag_search_keeps_task_scope_and_clamps_top_k():
    class _Retriever:
        def __init__(self):
            self.captured: dict = {}

        def search(self, query, market, secid, top_k=8, user_id=None):
            self.captured = {"query": query, "market": market, "secid": secid,
                             "top_k": top_k, "user_id": user_id}
            return [{"chunk_uid": "rag-1", "content": "营业收入 100 亿", "title": "年报"}]

    retriever = _Retriever()
    toolbox = EvidenceToolbox(retriever=retriever)

    items, detail = await toolbox.dispatch("rag_search", TASK, {
        "query": "营业收入", "top_k": 99,
        # 模型试图改写实体边界，必须被忽略
        "market": "HK_STOCK", "secid": "116.00700",
    })

    assert retriever.captured["market"] == "A_SHARE"
    assert retriever.captured["secid"] == "1.600519"
    assert retriever.captured["top_k"] == 6
    assert retriever.captured["user_id"] == 9
    assert len(items) == 1
    assert detail["query"] == "营业收入"


async def test_toolbox_web_search_and_financial_snapshot_delegate_to_providers():
    class _Tavily:
        async def search_once(self, query, market, secid):
            assert (query, market, secid) == ("中国平安 601318 公告", "A_SHARE", "1.601318")
            return EvidenceOutcome([_item("web-1", "EXTERNAL_WEB", "EXTERNAL")], {"hits": 1})

    class _Fundamentals:
        async def fetch(self, market, secid, limit=None):
            return {"currency": "CNY", "items": [
                {"reportDate": "2025-09-30", "reportType": "Q3", "revenue": "100", "netProfit": "10"},
            ]}

    toolbox = EvidenceToolbox(fundamental_provider=_Fundamentals(), tavily_provider=_Tavily())

    web_items, web_detail = await toolbox.dispatch(
        "web_search", {**TASK, "market": "A_SHARE", "secid": "1.601318"},
        {"query": "中国平安 601318 公告"})
    fund_items, fund_detail = await toolbox.dispatch("financial_snapshot", TASK, {})

    assert len(web_items) == 1 and web_detail["hits"] == 1
    assert len(fund_items) == 1 and fund_items[0].trust_level == TRUST_FILED
    assert fund_detail["hits"] == 1


async def test_toolbox_fetch_url_enforces_whitelist_and_extracts_text():
    async def fake_get(url: str) -> str:
        assert url == "https://data.eastmoney.com/notice/1.html"
        return ("<html><head><title>回购公告</title><script>alert(1)</script></head>"
                "<body><p>公司拟回购股份，金额不超过 10 亿元，回购期限为自董事会审议通过之日起"
                "十二个月内，资金来源为公司自有资金。具体回购数量以回购期满时实际回购的股份"
                "数量为准，本公告不构成任何投资建议。</p></body></html>")

    toolbox = EvidenceToolbox(http_get=fake_get, fetch_domains=["eastmoney.com"])

    items, detail = await toolbox.dispatch("fetch_url", TASK, {
        "url": "https://data.eastmoney.com/notice/1.html"})

    assert len(items) == 1
    assert items[0].title == "回购公告"
    assert "回购股份" in items[0].content
    assert "alert" not in items[0].content  # script 被剥离
    assert detail["host"] == "data.eastmoney.com"

    for blocked in (
            "http://127.0.0.1/a", "http://localhost/a", "file:///etc/passwd",
            "https://evil.example.com/a", "https://data.eastmoney.com:8443/a",
            "https://user:pass@data.eastmoney.com/a"):
        with pytest.raises(ToolBlockedError):
            await toolbox.dispatch("fetch_url", TASK, {"url": blocked})


async def test_agent_mode_runner_uses_tool_loop_and_counts_its_tokens():
    class StageLLM:
        def __init__(self):
            self.tool_rounds = 0
            self.stage_calls = 0

        async def chat(self, messages, **kwargs):
            if kwargs.get("tools"):
                self.tool_rounds += 1
                if self.tool_rounds == 1:
                    return _tool_response([_tool_call("financial_snapshot")], prompt=60, completion=20)
                return _response("取证完成", 30, 10)
            self.stage_calls += 1
            if self.stage_calls == 1:
                return _response("Stage1 纪要 [tool-1]", 120, 80)
            return _response(json.dumps(VALID_VALUATION, ensure_ascii=False), 200, 100)

    llm = StageLLM()
    toolbox = FakeToolbox({"financial_snapshot": ([_item("tool-1")], {"hits": 1})})
    runner = TwoStageValuationRunner(llm, tool_loop=EvidenceToolLoop(toolbox).gather)

    event = await runner.run(TASK)

    assert event["status"] == "SUCCEEDED"
    assert event["citations"]["report"]["toolTrace"]["mode"] == "AGENT"
    assert event["citations"]["report"]["toolTrace"]["toolCalls"] == 1
    if not event["citations"]["items"]:
        raise AssertionError(event["citations"])
    assert event["citations"]["items"][0]["chunk_uid"] == "tool-1"
    assert event["citations"]["items"][0]["cited"] is True
    # Stage1 120+80、Stage2 200+100，加 tool loop 两轮 60+20 / 30+10；成本面板不能少算
    assert event["promptTokens"] == 120 + 200 + 60 + 30
    assert event["completionTokens"] == 80 + 100 + 20 + 10


async def test_pipeline_mode_does_not_call_tool_loop():
    class StageOnlyLLM:
        def __init__(self):
            self.calls = 0

        async def chat(self, messages, **kwargs):
            assert "tools" not in kwargs, "PIPELINE 模式不应带 tools"
            self.calls += 1
            if self.calls == 1:
                return _response("Stage1 纪要", 10, 5)
            return _response(json.dumps(VALID_VALUATION, ensure_ascii=False), 10, 5)

    loop_called = {"value": False}

    async def tool_loop(_task, _llm):
        loop_called["value"] = True
        raise AssertionError("must not run")

    llm = StageOnlyLLM()
    runner = TwoStageValuationRunner(llm, tool_loop=tool_loop)

    event = await runner.run({**TASK, "evidenceMode": "PIPELINE"})

    assert event["status"] == "SUCCEEDED"
    assert loop_called["value"] is False


async def test_tool_loop_short_circuits_repeat_rag_search_after_empty_result():
    class _EmptyRagToolbox(FakeToolbox):
        def __init__(self):
            super().__init__()
            self.rag_calls = 0

        async def dispatch(self, name, task, args):
            if name == "rag_search":
                self.rag_calls += 1
                return [], {"hits": 0}
            return await super().dispatch(name, task, args)

    toolbox = _EmptyRagToolbox()
    llm = ScriptedLLM([
        LLMResponse(content="", prompt_tokens=20, completion_tokens=10,
                    tool_calls=[_tool_call("rag_search", {"query": "营收"}, "r1")]),
        LLMResponse(content="", prompt_tokens=30, completion_tokens=10,
                    tool_calls=[_tool_call("rag_search", {"query": "净利润"}, "r2")]),
        _response("取证完成"),
    ])
    loop = EvidenceToolLoop(toolbox, max_rounds=3, max_tool_calls=6)

    bundle = await loop.gather(TASK, llm)
    steps = bundle.report["toolTrace"]["steps"]

    assert toolbox.rag_calls == 1
    assert steps[0]["status"] == "OK" and steps[0]["items"] == 0
    assert steps[1]["status"] == "SKIPPED" and steps[1]["error"] == "rag_empty_for_entity"
    assert "请勿再次调用 rag_search" in llm.calls[1]["messages"][-1]["content"]
