"""Unit tests for AskDYP Context Engineering: intent routing, query rewrite & rolling summary."""
from __future__ import annotations

from agent.ask_context import classify_ask_intent
from agent.ask_dyp import AskDypRunner
from core.llm_client import LLMError, LLMResponse


class _RecordingRetriever:
    def __init__(self, hits=None):
        self._hits = hits if hits is not None else [
            {"chunk_uid": "c-1", "title": "年报", "content": "自由现金流稳健增长。", "score": 0.9}
        ]
        self.calls: list[tuple] = []

    def search(self, query, market, secid, top_k=6, user_id=None):
        self.calls.append((query, market, secid, top_k, user_id))
        return list(self._hits)


class _RecordingFundamentals:
    def __init__(self):
        self.calls = 0

    async def fetch(self, market, secid, limit=3):
        self.calls += 1
        return {
            "currency": "CNY",
            "items": [{"reportDate": "2026-06-30", "reportType": "H1", "revenue": "1000000000"}],
        }


class _StreamOnlyLLM:
    def __init__(self, text: str = "回答内容。"):
        self._text = text
        self.messages: list[list[dict]] = []

    async def stream_events(self, messages, **kwargs):
        self.messages.append(messages)
        yield {"type": "delta", "content": self._text}
        yield {"type": "usage", "usage": {"prompt_tokens": 20, "completion_tokens": 10}, "model": "fast-m"}


class _ChatAndStreamLLM(_StreamOnlyLLM):
    def __init__(self, chat_responses=None, *, chat_error: Exception | None = None, text: str = "回答内容。"):
        super().__init__(text=text)
        self._chat_responses = list(chat_responses or [])
        self._chat_error = chat_error
        self.chat_calls: list[list[dict]] = []

    async def chat(self, messages, **kwargs):
        self.chat_calls.append(messages)
        if self._chat_error is not None:
            raise self._chat_error
        if not self._chat_responses:
            return LLMResponse(content="", prompt_tokens=0, completion_tokens=0)
        return self._chat_responses.pop(0)


async def _collect(runner, request):
    return [ev async for ev in runner.stream(request)]


def _req(**overrides):
    data = {
        "user_id": 1,
        "market": "A_SHARE",
        "secid": "1.601318",
        "stock_name": "中国平安",
        "question": "这家公司的自由现金流怎么样？",
        "history": [],
    }
    data.update(overrides)
    return data


async def test_intent_routing_skips_retrieval_for_chitchat_and_general_philosophy():
    retriever = _RecordingRetriever()
    fundamentals = _RecordingFundamentals()
    quote_calls = []

    async def quote_fn(market, secid):
        quote_calls.append((market, secid))
        return {"last": "50.00", "asOf": "2026-12-23"}

    llm = _StreamOnlyLLM("你好，我们可以继续聊护城河与现金流。")
    runner = AskDypRunner(retriever, llm, quote_fn, fundamental_provider=fundamentals)

    # 1. Greeting chitchat skips RAG / fundamentals / quote
    greet_events = await _collect(runner, _req(question="你好！"))
    assert greet_events[-1]["event"] == "done"
    assert greet_events[-1]["data"]["contextMeta"]["intent"] == "CHITCHAT"
    assert retriever.calls == []
    assert fundamentals.calls == 0
    assert quote_calls == []

    # 2. General philosophy skips RAG / fundamentals / quote
    phil_events = await _collect(runner, _req(question="段永平常说的能力圈和本分是什么意思？"))
    assert phil_events[-1]["event"] == "done"
    assert phil_events[-1]["data"]["contextMeta"]["intent"] == "PHILOSOPHY_GENERAL"
    assert retriever.calls == []
    assert fundamentals.calls == 0
    assert quote_calls == []

    # 3. Company research runs all three
    comp_events = await _collect(runner, _req(question="这家公司的自由现金流怎么样？"))
    assert comp_events[-1]["event"] == "done"
    assert comp_events[-1]["data"]["contextMeta"]["intent"] == "COMPANY_RESEARCH"
    assert len(retriever.calls) == 1
    assert fundamentals.calls == 1
    assert len(quote_calls) == 1

    # 4. Unbound philosophy intent
    assert classify_ask_intent("高股息策略怎么看", unbound=True).intent == "UNBOUND_PHILOSOPHY"


async def test_multiturn_query_rewrite_deterministic_llm_and_fallback():
    history = [
        {"role": "user", "content": "中国平安的寿险新业务价值怎么样？"},
        {"role": "assistant", "content": "寿险新业务价值保持增长。"},
    ]

    # First turn never rewrites
    r0 = _RecordingRetriever()
    runner0 = AskDypRunner(r0, _StreamOnlyLLM())
    ev0 = await _collect(runner0, _req(question="营收表现如何？", history=[]))
    assert r0.calls[0][0] == "营收表现如何？"
    assert ev0[-1]["data"]["contextMeta"]["rewrittenQuery"] is None
    assert ev0[-1]["data"]["contextMeta"]["rewriteMethod"] == "none"

    # Follow-up with stream-only LLM uses deterministic rewrite
    r1 = _RecordingRetriever()
    runner1 = AskDypRunner(r1, _StreamOnlyLLM())
    ev1 = await _collect(runner1, _req(question="那它的自由现金流呢？", history=history))
    rewritten_q = r1.calls[0][0]
    assert "中国平安" in rewritten_q
    assert "自由现金流" in rewritten_q
    assert ev1[-1]["data"]["contextMeta"]["rewriteMethod"] == "deterministic"
    assert ev1[-1]["data"]["contextMeta"]["rewrittenQuery"] == rewritten_q

    # Follow-up with chat-capable LLM uses LLM rewrite and merges usage tokens
    r2 = _RecordingRetriever()
    llm2 = _ChatAndStreamLLM([
        LLMResponse(content="中国平安 自由现金流 寿险现金流质量", prompt_tokens=30, completion_tokens=12),
    ])
    runner2 = AskDypRunner(r2, llm2)
    ev2 = await _collect(runner2, _req(question="那它的自由现金流呢？", history=history))
    assert r2.calls[0][0] == "中国平安 自由现金流 寿险现金流质量"
    assert ev2[-1]["data"]["contextMeta"]["rewriteMethod"] == "llm"
    assert ev2[-1]["data"]["usage"] == {"promptTokens": 50, "completionTokens": 22}

    # LLM rewrite failure degrades cleanly to deterministic rewrite
    r3 = _RecordingRetriever()
    llm3 = _ChatAndStreamLLM(chat_error=LLMError("timeout", retryable=True))
    runner3 = AskDypRunner(r3, llm3)
    ev3 = await _collect(runner3, _req(question="那它的自由现金流呢？", history=history))
    assert "中国平安" in r3.calls[0][0]
    assert ev3[-1]["data"]["contextMeta"]["rewriteMethod"] == "deterministic"


async def test_rolling_history_summary_compression_short_long_and_over_budget():
    # Short history stays verbatim
    short_history = [
        {"role": "user" if i % 2 == 0 else "assistant", "content": f"第{i}条短消息"}
        for i in range(6)
    ]
    llm_short = _ChatAndStreamLLM()
    runner_short = AskDypRunner(_RecordingRetriever(), llm_short)
    ev_short = await _collect(runner_short, _req(question="请评价商业模式", history=short_history))
    meta_short = ev_short[-1]["data"]["contextMeta"]
    assert meta_short["historyTotal"] == 6
    assert meta_short["historyKept"] == 6
    assert meta_short["historyCompressed"] == 0
    assert meta_short["summaryMethod"] == "none"

    # Long history (16 messages) compresses oldest 8 and keeps latest 8
    long_history = [
        {"role": "user" if i % 2 == 0 else "assistant", "content": f"历史轮次{i}：讨论现金流与护城河"}
        for i in range(16)
    ]
    llm_long = _ChatAndStreamLLM([
        LLMResponse(content="中国平安 护城河 变化 现金流", prompt_tokens=15, completion_tokens=8),
        LLMResponse(content="- 已讨论早期护城河、渠道改革与现金流质量。", prompt_tokens=40, completion_tokens=15),
    ])
    runner_long = AskDypRunner(_RecordingRetriever(), llm_long)
    ev_long = await _collect(runner_long, _req(question="结合历史，护城河如何变化？", history=long_history))
    meta_long = ev_long[-1]["data"]["contextMeta"]
    assert meta_long["historyTotal"] == 16
    assert meta_long["historyKept"] == 8
    assert meta_long["historyCompressed"] == 8
    assert meta_long["summaryMethod"] == "llm"
    assert ev_long[-1]["data"]["usage"]["promptTokens"] >= 60
    assert ev_long[-1]["data"]["usage"]["completionTokens"] >= 25
    sent_messages = llm_long.messages[0]
    assert any("更早对话滚动摘要" in m["content"] for m in sent_messages if m["role"] == "system")

    # Over-budget character length (6 long messages > 4000 chars) also compresses
    huge_history = [
        {"role": "user" if i % 2 == 0 else "assistant", "content": f"长文{i}：" + ("财报数据" * 220)}
        for i in range(6)
    ]
    runner_huge = AskDypRunner(_RecordingRetriever(), _StreamOnlyLLM())
    ev_huge = await _collect(runner_huge, _req(question="继续看现金流", history=huge_history))
    meta_huge = ev_huge[-1]["data"]["contextMeta"]
    assert meta_huge["historyCompressed"] > 0
    assert meta_huge["summaryMethod"] == "deterministic"


async def test_context_engineering_preserves_ah_isolation_and_price_tier_guard():
    retriever = _RecordingRetriever()
    llm = _StreamOnlyLLM("建议买入价 45 元，目标价 60 元。")
    runner = AskDypRunner(retriever, llm)

    bad_scope = await _collect(runner, _req(market="HK_STOCK", secid="1.601318"))
    assert bad_scope[-1]["event"] == "error"
    assert bad_scope[-1]["data"]["code"] == "INVALID_SCOPE"
    assert retriever.calls == []

    blocked = await _collect(runner, _req(
        market="HK_STOCK",
        secid="116.00700",
        stock_name="腾讯控股",
        question="这家公司的盈利质量如何？",
    ))
    assert retriever.calls[-1][1:3] == ("HK_STOCK", "116.00700")
    assert blocked[-1]["event"] == "error"
    assert blocked[-1]["data"]["code"] == "PRICE_TIER_BLOCKED"
