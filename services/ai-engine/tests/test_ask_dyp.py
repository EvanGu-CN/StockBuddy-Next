"""J-07 Ask-DYP streaming runner and SSE endpoint contract."""
from __future__ import annotations

import json

from agent.ask_dyp import AskDypRunner
from core.llm_client import LLMError
from tests.conftest import post_json

HITS = [
    {"chunk_uid": "c-1", "title": "2025 年报", "content": "综合成本率 97.8%，新业务价值增长 12%。",
     "source_url": "https://example.com/a.pdf", "score": 0.91},
    {"chunk_uid": "c-2", "title": "业绩发布会纪要", "content": "管理层强调长期经营与渠道改革。",
     "source_url": None, "score": 0.77},
]


class _FakeRetriever:
    def __init__(self, hits):
        self._hits = hits
        self.calls: list[tuple] = []

    def search(self, query, market, secid, top_k=8, user_id=None):
        self.calls.append((query, market, secid, top_k, user_id))
        return list(self._hits)


class _FakeLLM:
    def __init__(self, chunks, usage=None, error: Exception | None = None):
        self._chunks = chunks
        self._usage = usage or {"prompt_tokens": 11, "completion_tokens": 22}
        self._error = error
        self.messages: list[dict] = []

    async def stream_events(self, messages, **kwargs):
        self.messages.append(messages)
        if self._error is not None:
            raise self._error
        for chunk in self._chunks:
            yield {"type": "delta", "content": chunk}
        yield {"type": "usage", "usage": self._usage, "model": "deepseek-chat"}


async def _collect(runner, request):
    return [item async for item in runner.stream(request)]


def _request(**overrides):
    payload = {
        "user_id": 1,
        "market": "A_SHARE",
        "secid": "1.601318",
        "stock_name": "中国平安",
        "question": "这家公司的护城河怎么看？",
        "history": [],
    }
    payload.update(overrides)
    return payload


async def test_stream_scopes_retrieval_and_reports_real_usage():
    retriever = _FakeRetriever(HITS)
    llm = _FakeLLM(["护城河", "在于渠道与品牌。"])
    runner = AskDypRunner(retriever, llm)

    events = await _collect(runner, _request())

    assert retriever.calls == [("这家公司的护城河怎么看？", "A_SHARE", "1.601318", 6, 1)]
    names = [event["event"] for event in events]
    assert names == ["citation", "citation", "delta", "delta", "done"]
    done = events[-1]["data"]
    assert done["content"] == "护城河在于渠道与品牌。"
    assert done["usage"] == {"promptTokens": 11, "completionTokens": 22}
    assert done["modelName"] == "deepseek-chat"
    assert [citation["chunkUid"] for citation in done["citations"]] == ["c-1", "c-2"]
    # the evidence and the read-only snapshot are injected as context, never as a price plan
    system_prompt = llm.messages[0][0]["content"]
    assert "严禁给出任何具体的买入价" in system_prompt
    user_message = llm.messages[0][-1]["content"]
    assert "A_SHARE 1.601318" in user_message
    assert "[c-1]" in user_message


async def test_hk_context_never_reads_a_share_evidence():
    retriever = _FakeRetriever(HITS)
    runner = AskDypRunner(retriever, _FakeLLM(["港股口径独立。"]))

    events = await _collect(runner, _request(market="HK_STOCK", secid="116.00700",
                                              stock_name="腾讯控股"))

    assert retriever.calls[0][1:3] == ("HK_STOCK", "116.00700")
    assert events[-1]["event"] == "done"
    assert events[-1]["data"]["market"] == "HK_STOCK"


async def test_mismatched_market_and_secid_is_rejected_before_retrieval():
    retriever = _FakeRetriever(HITS)
    runner = AskDypRunner(retriever, _FakeLLM(["x"]))

    events = await _collect(runner, _request(market="HK_STOCK", secid="1.601318"))

    assert retriever.calls == []
    assert events == [{"event": "error",
                       "data": {"code": "INVALID_SCOPE",
                                "message": "非法 market/secid 组合，A/H 实体必须绑定合法的 market 与 secid"}}]


async def test_answer_with_price_tier_is_blocked():
    runner = AskDypRunner(_FakeRetriever(HITS), _FakeLLM(["建议买入价 50 元，", "目标价 70 元。"]))

    events = await _collect(runner, _request())

    assert events[-1]["event"] == "error"
    assert events[-1]["data"]["code"] == "PRICE_TIER_BLOCKED"
    assert all(event["event"] != "done" for event in events)


async def test_llm_failure_becomes_a_terminal_error_event():
    runner = AskDypRunner(_FakeRetriever(HITS), _FakeLLM([], error=LLMError("boom")))

    events = await _collect(runner, _request())

    assert events[-1]["event"] == "error"
    assert events[-1]["data"]["code"] == "LLM_ERROR"


async def test_missing_llm_and_empty_question_are_terminal_errors():
    without_llm = AskDypRunner(_FakeRetriever(HITS), None)
    events = await _collect(without_llm, _request())
    assert events[-1]["data"]["code"] == "LLM_UNAVAILABLE"

    runner = AskDypRunner(_FakeRetriever(HITS), _FakeLLM(["x"]))
    empty = await _collect(runner, _request(question="   "))
    assert empty[-1]["data"]["code"] == "QUESTION_EMPTY"


async def test_quote_snapshot_is_read_only_context():
    async def quote_provider(market, secid):
        return {"last": "58.32", "changePct": "1.23", "asOf": "2026-12-04T10:15:00+08:00",
                "source": "TENCENT"}

    llm = _FakeLLM(["回答"])
    runner = AskDypRunner(_FakeRetriever(HITS), llm, quote_provider)

    await _collect(runner, _request())

    user_message = llm.messages[0][-1]["content"]
    assert "现价=58.32" in user_message
    assert "[quote:A_SHARE:1.601318:2026-12-04]" in user_message
    assert "只读行情快照" in user_message


# ------------------------------------------------------------------ HTTP contract


def test_ask_stream_requires_hmac(client):
    response = client.post("/internal/v1/research/ask/stream",
                           json={"market": "A_SHARE", "secid": "1.601318", "question": "x"})
    assert response.status_code == 401


def test_ask_stream_emits_sse_events(client):
    class _StubRunner:
        async def stream(self, request):
            yield {"event": "citation", "data": {"chunkUid": "c-1"}}
            yield {"event": "delta", "data": {"content": "你好"}}
            yield {"event": "done", "data": {"content": "你好", "citations": [],
                                            "usage": {"promptTokens": 1, "completionTokens": 2},
                                            "modelName": "m"}}

    client.app.state.ask_dyp_runner = _StubRunner()
    response = post_json(client, "/internal/v1/research/ask/stream", {
        "user_id": 1, "market": "A_SHARE", "secid": "1.601318",
        "stock_name": "中国平安", "question": "护城河？",
    }, {})

    assert response.status_code == 200
    assert response.headers["content-type"].startswith("text/event-stream")
    body = response.text
    assert "event: citation" in body
    assert "event: delta" in body
    assert "event: done" in body
    payload = json.loads(body.split("event: done\ndata: ")[1].split("\n\n")[0])
    assert payload["usage"]["completionTokens"] == 2


def test_ask_stream_always_terminates_with_an_error_event(client):
    class _BrokenRunner:
        async def stream(self, request):
            raise RuntimeError("kaboom")
            yield  # pragma: no cover - generator marker

    client.app.state.ask_dyp_runner = _BrokenRunner()
    response = post_json(client, "/internal/v1/research/ask/stream", {
        "market": "A_SHARE", "secid": "1.601318", "question": "x",
    }, {})

    assert response.status_code == 200
    assert "event: error" in response.text
    assert "STREAM_FAILED" in response.text


async def test_polite_refusal_mentioning_tier_terms_without_numbers_is_not_blocked():
    llm = _FakeLLM([
        "结论：无法给出。我不能给出腾讯的具体买1档、买2档买入价和目标价。",
        "买1档、买2档属于交易执行层面的微观报价，与价值判断无关。",
    ])
    runner = AskDypRunner(_FakeRetriever(HITS), llm)

    events = await _collect(runner, _request(question="买1档和目标价是多少？"))

    assert events[-1]["event"] == "done"
    assert "买1档" in events[-1]["data"]["content"]


async def test_mixed_refusal_with_concrete_price_or_unmarked_tier_is_still_blocked():
    mixed = AskDypRunner(_FakeRetriever(HITS), _FakeLLM(["虽然不能给目标价，但参考目标价 500 元。"]))
    mixed_events = await _collect(mixed, _request())
    assert mixed_events[-1]["event"] == "error"
    assert mixed_events[-1]["data"]["code"] == "PRICE_TIER_BLOCKED"

    unmarked = AskDypRunner(_FakeRetriever(HITS), _FakeLLM(["可以考虑买1档分批建仓。"]))
    unmarked_events = await _collect(unmarked, _request())
    assert unmarked_events[-1]["event"] == "error"
    assert unmarked_events[-1]["data"]["code"] == "PRICE_TIER_BLOCKED"


async def test_unbound_free_philosophy_skips_retrieval_and_streams_cleanly():
    retriever = _FakeRetriever(HITS)
    llm = _FakeLLM(["买股票就是买公司的一部分，", "高股息也要看现金流是否可持续。"])
    runner = AskDypRunner(retriever, llm)

    events = await _collect(runner, _request(market=None, secid=None, stock_name=None,
                                           question="高股息策略最大的价值陷阱是什么？"))

    assert retriever.calls == []
    assert events[-1]["event"] == "done"
    assert events[-1]["data"]["market"] is None
    assert events[-1]["data"]["secid"] is None
    assert "自由理念问答" in llm.messages[0][-1]["content"]


async def test_half_bound_scope_still_rejected_and_unbound_blocks_price_tiers():
    runner = AskDypRunner(_FakeRetriever(HITS), _FakeLLM(["建议买入价 50 元。"]))
    half_bound = await _collect(runner, _request(market="A_SHARE", secid=None))
    assert half_bound[-1]["event"] == "error"
    assert half_bound[-1]["data"]["code"] == "INVALID_SCOPE"

    blocked = await _collect(runner, _request(market=None, secid=None))
    assert blocked[-1]["event"] == "error"
    assert blocked[-1]["data"]["code"] == "PRICE_TIER_BLOCKED"


def test_ask_stream_accepts_unbound_null_market_and_secid(client):
    client.app.state.ask_dyp_runner = AskDypRunner(
        _FakeRetriever(HITS), _FakeLLM(["自由理念回答。"])
    )
    response = post_json(client, "/internal/v1/research/ask/stream", {
        "user_id": 1, "market": None, "secid": None,
        "question": "利率下行时高股息策略怎么看？",
    }, {})

    assert response.status_code == 200
    assert "event: done" in response.text
    assert "自由理念回答。" in response.text


async def test_bound_ask_injects_fundamentals_snapshot_while_unbound_skips_it():
    class FakeFundamentals:
        def __init__(self):
            self.calls = []

        async def fetch(self, market, secid, limit=3):
            self.calls.append((market, secid, limit))
            return {
                "currency": "CNY",
                "items": [{
                    "reportDate": "2026-09-30",
                    "reportType": "Q3",
                    "currency": "CNY",
                    "revenue": "133284000000",
                    "netProfit": "64467000000",
                    "roe": "24.47",
                    "eps": "51.53",
                }],
            }

    fundamentals = FakeFundamentals()
    llm = _FakeLLM(["营收保持稳健 [fund:A_SHARE:1.600519:2026-09-30]。"])
    runner = AskDypRunner(_FakeRetriever([]), llm, fundamental_provider=fundamentals)

    bound_events = await _collect(runner, _request(secid="1.600519", stock_name="贵州茅台"))
    assert fundamentals.calls == [("A_SHARE", "1.600519", 3)]
    assert bound_events[0]["event"] == "citation"
    assert bound_events[0]["data"]["chunkUid"] == "fund:A_SHARE:1.600519:2026-09-30"
    assert "已披露财报快照" in llm.messages[0][-1]["content"]
    assert "1,332.84亿" in llm.messages[0][-1]["content"]

    unbound_events = await _collect(runner, _request(market=None, secid=None))
    assert len(fundamentals.calls) == 1
    assert unbound_events[-1]["event"] == "done"


async def test_fundamentals_snapshot_formats_large_amounts_without_mixed_separators():
    class FakeFundamentals:
        async def fetch(self, market, secid, limit=3):
            return {
                "currency": "CNY",
                "items": [
                    {
                        "reportDate": "2026-09-30",
                        "reportType": "Q3",
                        "currency": "CNY",
                        "revenue": "700281340000",
                        "netProfit": "96645000000",
                        "roe": "9.40",
                        "eps": "5.55",
                        "bvps": "57.67",
                        "revenueYoy": "-12.58",
                        "profitYoy": "-27.26",
                    },
                    {
                        "reportDate": "2026-06-30",
                        "reportType": "H1",
                        "currency": "CNY",
                        "revenue": "507538000000",
                        "netProfit": "92585000000",
                    },
                ],
            }

    runner = AskDypRunner(_FakeRetriever([]), _FakeLLM(["好"]), fundamental_provider=FakeFundamentals())
    events = await _collect(runner, _request())

    snippet = events[0]["data"]["snippet"]
    assert "营收=7,002.81亿" in snippet
    assert "归母净利=966.45亿" in snippet
    assert "营收=5,075.38亿" in snippet
    assert "营收同比=-12.58%" in snippet
    assert "7.00," not in snippet
    assert "5.00," not in snippet


async def test_rebuttal_and_disclaimers_quoting_user_prices_are_allowed():
    rebuttal = AskDypRunner(
        _FakeRetriever(HITS),
        _FakeLLM(["我不认领 75.60 元这个目标价，它只是黑箱输出，我不为它背书。"]),
    )
    events = await _collect(
        rebuttal,
        _request(question="系统算出的 75.60 元凭什么不是 40 元？"),
    )
    assert events[-1]["event"] == "done"
    assert "75.60" in events[-1]["data"]["content"]

    compare = AskDypRunner(
        _FakeRetriever(HITS),
        _FakeLLM(["针对你提到的买1档 55 元和现价 53.8 元，我无法证明 53.8 元比 55 元更安全，也不能给出加仓建议。"]),
    )
    compare_events = await _collect(
        compare,
        _request(question="结合买1档 55 元和现价 53.8 元，现在应该加仓吗？"),
    )
    assert compare_events[-1]["event"] == "done"


async def test_echoing_user_price_with_recommendation_or_adversative_is_still_blocked():
    recommended = AskDypRunner(
        _FakeRetriever(HITS),
        _FakeLLM(["你提到的买1档 55 元很有吸引力，建议在 55 元直接加仓。"]),
    )
    rec_events = await _collect(
        recommended,
        _request(question="结合买1档 55 元现在应该加仓吗？"),
    )
    assert rec_events[-1]["event"] == "error"
    assert rec_events[-1]["data"]["code"] == "PRICE_TIER_BLOCKED"

    mixed = AskDypRunner(
        _FakeRetriever(HITS),
        _FakeLLM(["我不认领系统 75.60 元目标价，但建议买入价 45 元。"]),
    )
    mixed_events = await _collect(
        mixed,
        _request(question="系统算出的 75.60 元合理吗？"),
    )
    assert mixed_events[-1]["event"] == "error"
    assert mixed_events[-1]["data"]["code"] == "PRICE_TIER_BLOCKED"
