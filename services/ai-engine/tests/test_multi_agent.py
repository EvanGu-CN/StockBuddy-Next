"""多 Agent 团队：三个独立 Worker + 仲裁，边界、降级与 trace。"""
from __future__ import annotations

import json

import pytest

from agent.multi_agent import ROLES, MultiAgentResearchRunner
from agent.research_runner import ResearchRunner
from core.llm_client import LLMResponse
from evidence.bundle import TRUST_EXTERNAL, TRUST_FILED, TRUST_USER_DOC, EvidenceItem


class _FakeToolbox:
    def specs(self):
        return [
            {"type": "function", "function": {"name": "financial_snapshot", "description": "",
                                              "parameters": {"type": "object", "properties": {}}}},
            {"type": "function", "function": {"name": "rag_search", "description": "",
                                              "parameters": {"type": "object", "properties": {}}}},
            {"type": "function", "function": {"name": "web_search", "description": "",
                                              "parameters": {"type": "object", "properties": {}}}},
        ]

    async def dispatch(self, name, task, args):
        if name == "financial_snapshot":
            return [EvidenceItem("c-fin", "FUNDAMENTALS", TRUST_FILED, "财报", "营业收入 800 亿元",
                                 "A_SHARE", "1.600519", as_of="2025-12-31")], {"hits": 1}
        if name == "rag_search":
            return [EvidenceItem("c-risk", "RAG", TRUST_USER_DOC, "风险", "公司涉及诉讼，尚未开庭",
                                 "A_SHARE", "1.600519", as_of="2026-06-30")], {"hits": 1}
        if name == "web_search":
            return [EvidenceItem("c-val", "EXTERNAL_WEB", TRUST_EXTERNAL, "估值", "行业 PE 约 12 倍",
                                 "A_SHARE", "1.600519", as_of="2026-06-01")], {"hits": 1}
        raise AssertionError(f"unexpected tool {name}")


class _FakeLLM:
    def __init__(self, *, fail_workers: bool = False, uncited_risk: bool = False,
                 ghost_citation: bool = False, financial_bad_tool: bool = False) -> None:
        self.fail_workers = fail_workers
        self.uncited_risk = uncited_risk
        self.ghost_citation = ghost_citation
        self.financial_bad_tool = financial_bad_tool
        self.calls: list[list[dict]] = []

    async def chat(self, messages, tools=None, **kwargs):
        self.calls.append(messages)
        system = str(messages[0].get("content") or "")
        if "仲裁 Agent" in system:
            return LLMResponse(
                content="## 财务事实\n营业收入 800 亿元 [c-fin]\n"
                        "## 风险与反证\n公司涉及诉讼 [c-risk]\n"
                        "## 估值线索\n行业 PE 约 12 倍 [c-val]\n"
                        "## 仲裁结论\n仅覆盖有引用证据。[c-fin]",
                prompt_tokens=10, completion_tokens=20, model="fake-moderator")
        if self.fail_workers:
            raise RuntimeError("fake llm down")

        role = next((name for name in ("财务 Agent", "风险 Agent", "估值 Agent")
                     if name in system), "")
        if role == "风险 Agent" and self.uncited_risk:
            return LLMResponse(
                content=json.dumps({"summary": "风险结论没有引用", "citations": [],
                                    "gaps": ["缺公告"]}, ensure_ascii=False),
                prompt_tokens=5, completion_tokens=5, model="fake-worker")
        already_called = any(message.get("role") == "tool" for message in messages)
        if not already_called:
            tool = {"财务 Agent": "financial_snapshot", "风险 Agent": "rag_search",
                    "估值 Agent": "web_search"}.get(role, "rag_search")
            if role == "财务 Agent" and self.financial_bad_tool:
                tool = "fetch_url"
            return LLMResponse(
                content="",
                tool_calls=[{"id": f"call-{role}", "function": {
                    "name": tool, "arguments": json.dumps({"query": "测试查询"})}}],
                prompt_tokens=5, completion_tokens=5, model="fake-worker")

        if role == "风险 Agent" and self.uncited_risk:
            payload = {"summary": "风险结论没有引用", "citations": [], "gaps": ["缺公告"]}
        elif self.ghost_citation:            payload = {"summary": "引用不存在的证据", "citations": ["ghost"], "gaps": []}
        else:
            uid = {"财务 Agent": "c-fin", "风险 Agent": "c-risk", "估值 Agent": "c-val"}[role]
            payload = {"summary": f"{role}结论 [{uid}]", "citations": [uid], "gaps": []}
        return LLMResponse(content=json.dumps(payload, ensure_ascii=False),
                           prompt_tokens=5, completion_tokens=5, model="fake-worker")


class _BudgetExhaustedLLM:
    """第一轮同时用掉两次工具调用，验证仍有「不带工具」的收口机会。"""

    async def chat(self, messages, tools=None, **kwargs):
        system = str(messages[0].get("content") or "")
        if "仲裁 Agent" in system:
            return LLMResponse(content="## 仲裁结论\n营业收入 800 亿元 [c-fin]", prompt_tokens=1,
                               completion_tokens=1, model="fake")
        if tools:
            return LLMResponse(
                content="",
                tool_calls=[
                    {"id": "c1", "function": {"name": "financial_snapshot",
                                              "arguments": "{}"}},
                    {"id": "c2", "function": {"name": "rag_search",
                                              "arguments": json.dumps({"query": "营收"})}},
                ],
                prompt_tokens=1, completion_tokens=1, model="fake")
        return LLMResponse(content=json.dumps(
            {"summary": "财务 Agent 收口结论 [c-fin]", "citations": ["c-fin"], "gaps": []},
            ensure_ascii=False), prompt_tokens=1, completion_tokens=1, model="fake")


def _task(method: str = "TEAM_MULTI_AGENT") -> dict:
    return {
        "subTaskId": "st-ma-1", "batchId": "b-ma-1", "userId": 7,
        "market": "A_SHARE", "secid": "1.600519", "stockName": "贵州茅台",
        "methodType": method, "question": "多 Agent 评估贵州茅台",
        "deadlineEpochMs": 9_999_999_999_999, "facts": {"营业收入": "800"},
    }


async def test_three_workers_run_with_distinct_tools_and_moderator():
    result = await MultiAgentResearchRunner(_FakeLLM(), _FakeToolbox()).run(_task())

    assert result["status"] == "SUCCEEDED"
    roles = {role["role"]: role for role in result["agentTrace"]["roles"]}
    assert set(roles) == {"financial", "risk", "valuation", "moderator"}
    assert roles["financial"]["toolCalls"] >= 1
    assert roles["risk"]["toolCalls"] >= 1
    assert roles["valuation"]["toolCalls"] >= 1
    assert result["agentTrace"]["ledger"]["total"] == 3
    assert result["agentTrace"]["arbitration"]["supportedRoles"] == [
        "financial", "risk", "valuation"]
    assert "[c-fin]" in result["reportMarkdown"]
    assert "## 证据与引用" in result["reportMarkdown"]


def test_role_tool_whitelists_are_different():
    financial = next(role for role in ROLES if role.key == "financial")
    risk = next(role for role in ROLES if role.key == "risk")
    valuation = next(role for role in ROLES if role.key == "valuation")

    assert "web_search" in financial.tools
    assert "financial_details" in financial.tools
    assert "segment_breakdown" in financial.tools
    assert "fetch_url" not in financial.tools
    assert "quote_snapshot" not in financial.tools
    assert "financial_details" in risk.tools
    assert "financial_snapshot" not in risk.tools
    assert "segment_breakdown" not in risk.tools
    assert "financial_details" in valuation.tools
    assert "fetch_url" not in valuation.tools


async def test_worker_cannot_call_a_tool_outside_its_whitelist():
    result = await MultiAgentResearchRunner(
        _FakeLLM(financial_bad_tool=True), _FakeToolbox()).run(_task())

    financial = next(role for role in result["agentTrace"]["roles"]
                     if role["role"] == "financial")
    blocked = [step for step in financial["steps"] if step["status"] == "BLOCKED"]
    assert blocked and "not allowed" in blocked[0]["error"]


async def test_uncited_finding_is_dropped_by_arbitration():
    result = await MultiAgentResearchRunner(
        _FakeLLM(uncited_risk=True), _FakeToolbox()).run(_task())

    assert result["status"] == "PARTIAL_DEGRADED"
    assert result["errorCode"] == "MULTI_AGENT_PARTIAL"
    assert "risk" in result["agentTrace"]["arbitration"]["droppedRoles"]
    assert "risk" not in result["agentTrace"]["arbitration"]["supportedRoles"]


async def test_ghost_citation_is_rejected_and_falls_back():
    result = await MultiAgentResearchRunner(
        _FakeLLM(ghost_citation=True), _FakeToolbox()).run(_task())

    financial = next(role for role in result["agentTrace"]["roles"]
                     if role["role"] == "financial")
    assert "ghost" not in financial["citations"]
    assert financial["fallback"] is True
    assert "[c-fin]" in result["reportMarkdown"]


async def test_tool_budget_exhaustion_still_allows_a_no_tool_synthesis_turn():
    result = await MultiAgentResearchRunner(
        _BudgetExhaustedLLM(), _FakeToolbox(), max_tool_calls_per_worker=2).run(_task())

    financial = next(role for role in result["agentTrace"]["roles"]
                     if role["role"] == "financial")
    assert financial["toolCalls"] == 2
    assert financial["fallback"] is False
    assert financial["citations"] == ["c-fin"]
    assert "收口结论" in financial["summary"]


def test_multi_agent_default_budgets_support_deeper_tool_research():
    runner = MultiAgentResearchRunner(_FakeLLM(), _FakeToolbox())
    assert runner._max_rounds == 3
    assert runner._max_tool_calls == 5
    assert runner._token_budget_per_worker == 24000
    assert runner._overall_timeout == 180.0
    assert runner._moderator_max_tokens == 8192
    assert runner._max_tokens_per_round == 4096


async def test_all_workers_fail_gives_evidence_insufficient():
    result = await MultiAgentResearchRunner(
        _FakeLLM(fail_workers=True), _FakeToolbox()).run(_task())

    assert result["status"] == "PARTIAL_DEGRADED"
    assert result["errorCode"] == "EVIDENCE_INSUFFICIENT"
    assert "证据不足" in result["reportMarkdown"]


async def test_research_runner_routes_multi_agent_mode():
    runner = ResearchRunner(None, llm=_FakeLLM(), evidence_toolbox=_FakeToolbox())

    event = await runner.run(_task())

    assert event["methodType"] == "TEAM_MULTI_AGENT"
    assert event["status"] == "SUCCEEDED"
    assert event["agentTrace"]["mode"] == "MULTI_AGENT"
    assert event["agentTrace"]["roles"]
    assert event["promptTokens"] > 0
    assert event["completionTokens"] > 0
    assert event["modelUsed"] == "fake-moderator"
    assert event["groundingScore"] > 0


async def test_multi_agent_mode_degrades_when_dependencies_missing():
    runner = ResearchRunner(None)

    event = await runner.run(_task())

    assert event["status"] == "PARTIAL_DEGRADED"
    assert event["errorCode"] == "MULTI_AGENT_UNAVAILABLE"
    assert "多 Agent 未启用" in event["reportMarkdown"]


async def test_moderator_uses_expanded_token_budget_and_trims_dangling_citation():
    from agent.multi_agent import MultiAgentResearchRunner
    from core.llm_client import LLMResponse

    captured_max_tokens: list[int | None] = []

    class _TruncatingModeratorLLM(_FakeLLM):
        async def chat(self, messages, *, tools=None, **kwargs):
            if tools is None and "仲裁" in messages[0]["content"]:
                captured_max_tokens.append(kwargs.get("max_tokens"))
                return LLMResponse(
                    content="## 财务事实\n- 营收稳健 [c-fin]\n\n## 风险与反证\n- 暂无重大风险 [c-risk]\n\n"
                            "## 估值线索\n- 估值处于中位 [c-val",
                    prompt_tokens=100, completion_tokens=200, model="stub-mod",
                )
            return await super().chat(messages, tools=tools, **kwargs)

    result = await MultiAgentResearchRunner(_TruncatingModeratorLLM(), _FakeToolbox()).run(_task())

    assert captured_max_tokens and captured_max_tokens[0] >= 2000
    assert not result["reportMarkdown"].split("## 证据与引用")[0].rstrip().endswith("[c-val")
    assert result["agentTrace"]["arbitration"]["invalidCitations"] == 0


async def test_moderator_handles_domain_brackets_and_multi_uid_tags_without_fallback():
    class _DomainBracketModeratorLLM(_FakeLLM):
        async def chat(self, messages, *, tools=None, **kwargs):
            if tools is None and "仲裁" in messages[0]["content"]:
                return LLMResponse(
                    content="## 核心结论与投资画像\n中国平安 [601318] 与 H 股 [2318.HK] 估值分开看 [c-fin, c-val]。\n\n"
                            "## 财务表现与盈利质量\n营业收入 800 亿元 【c-fin】。\n",
                    prompt_tokens=50, completion_tokens=60, model="stub-mod",
                )
            return await super().chat(messages, tools=tools, **kwargs)

    result = await MultiAgentResearchRunner(_DomainBracketModeratorLLM(), _FakeToolbox()).run(_task())
    moderator = next(r for r in result["agentTrace"]["roles"] if r["role"] == "moderator")

    assert moderator["status"] == "OK"
    assert not moderator.get("fallback")
    assert result["agentTrace"]["arbitration"]["invalidCitations"] == 0
    assert "[c-fin] [c-val]" in result["reportMarkdown"]
    assert "[c-fin]" in result["reportMarkdown"]
    assert "[601318]" in result["reportMarkdown"]
    assert "[2318.HK]" in result["reportMarkdown"]


async def test_moderator_strips_only_fabricated_uid_when_valid_citations_exist():
    class _OneBadTagModeratorLLM(_FakeLLM):
        async def chat(self, messages, *, tools=None, **kwargs):
            if tools is None and "仲裁" in messages[0]["content"]:
                return LLMResponse(
                    content="## 核心结论与投资画像\n营业收入 800 亿元 [c-fin]，"
                            "另见虚假标签 [web:deadbeef1234]。",
                    prompt_tokens=50, completion_tokens=60, model="stub-mod",
                )
            return await super().chat(messages, tools=tools, **kwargs)

    result = await MultiAgentResearchRunner(_OneBadTagModeratorLLM(), _FakeToolbox()).run(_task())
    moderator = next(r for r in result["agentTrace"]["roles"] if r["role"] == "moderator")

    assert moderator["status"] == "OK"
    assert not moderator.get("fallback")
    assert result["agentTrace"]["arbitration"]["invalidCitations"] == 1
    assert "[c-fin]" in result["reportMarkdown"]
    assert "deadbeef1234" not in result["reportMarkdown"]


async def test_worker_short_circuits_repeat_empty_rag_search():
    class _EmptyRagToolbox(_FakeToolbox):
        def __init__(self):
            self.rag_calls = 0

        async def dispatch(self, name, task, args):
            if name == "rag_search":
                self.rag_calls += 1
                return [], {"hits": 0}
            return await super().dispatch(name, task, args)

    class _RepeatRagLLM(_FakeLLM):
        async def chat(self, messages, tools=None, **kwargs):
            system = str(messages[0].get("content") or "")
            if "风险 Agent" in system:
                tool_msgs = [m for m in messages if m.get("role") == "tool"]
                if len(tool_msgs) == 0:
                    return LLMResponse(
                        content="",
                        tool_calls=[
                            {"id": "r1", "function": {"name": "rag_search", "arguments": '{"query":"q1"}'}},
                            {"id": "r2", "function": {"name": "rag_search", "arguments": '{"query":"q2"}'}},
                        ],
                        prompt_tokens=1, completion_tokens=1, model="fake",
                    )
                if len(tool_msgs) == 2:
                    return LLMResponse(
                        content="",
                        tool_calls=[
                            {"id": "r3", "function": {"name": "rag_search", "arguments": '{"query":"q3"}'}},
                        ],
                        prompt_tokens=1, completion_tokens=1, model="fake",
                    )
                return LLMResponse(
                    content=json.dumps({"summary": "无内部文档", "citations": [], "gaps": ["缺 RAG"]}, ensure_ascii=False),
                    prompt_tokens=1, completion_tokens=1, model="fake",
                )
            return await super().chat(messages, tools=tools, **kwargs)

    toolbox = _EmptyRagToolbox()
    result = await MultiAgentResearchRunner(_RepeatRagLLM(), toolbox).run(_task())
    risk = next(r for r in result["agentTrace"]["roles"] if r["role"] == "risk")
    skipped = [s for s in risk["steps"] if s["tool"] == "rag_search" and s["status"] == "SKIPPED"]

    assert toolbox.rag_calls == 1
    assert len(skipped) >= 1
    assert skipped[0]["error"] == "rag_empty_for_entity"


async def test_enriched_citations_preserve_metadata():
    result = await MultiAgentResearchRunner(_FakeLLM(), _FakeToolbox()).run(_task())
    cit_map = {c["chunk_uid"]: c for c in result["citations"]}
    assert cit_map["c-fin"]["source_type"] == "FUNDAMENTALS"
    assert cit_map["c-fin"]["title"] == "财报"
    assert cit_map["c-fin"]["as_of"] == "2025-12-31"
    assert "800 亿元" in cit_map["c-fin"]["snippet"]


async def test_valuation_history_evidence_provider_calculates_decimal_stats():
    from evidence.providers import ValuationHistoryEvidenceProvider

    class _FakeValHistProvider:
        async def fetch(self, market, secid, years=5):
            return {
                "market": market,
                "secid": secid,
                "items": [
                    {"tradeDate": "2026-12-18", "peTtm": "10.0", "pbMrq": "1.2"},
                    {"tradeDate": "2025-12-18", "peTtm": "12.0", "pbMrq": "1.0"},
                    {"tradeDate": "2024-12-18", "peTtm": "8.0", "pbMrq": "0.8"},
                    {"tradeDate": "2023-12-18", "peTtm": "14.0", "pbMrq": "1.4"},
                ],
            }

    outcome = await ValuationHistoryEvidenceProvider(_FakeValHistProvider(), years=5).gather(
        {"market": "A_SHARE", "secid": "1.601318", "stockName": "中国平安"}
    )
    assert len(outcome.items) == 1
    item = outcome.items[0]
    assert item.source_type == "VALUATION_HISTORY"
    assert item.as_of == "2026-12-18"
    # sorted PE: [8, 10, 12, 14] -> median 11.00, pct(<=10) = 2/4 = 50.0%
    assert "当前 10.00 倍" in item.content
    assert "中位数 11.00 倍" in item.content
    assert "历史分位 50.0%" in item.content
    # sorted PB: [0.8, 1.0, 1.2, 1.4] -> median 1.10, pct(<=1.2) = 3/4 = 75.0%
    assert "PB(MRQ)：当前 1.20 倍" in item.content
    assert "中位数 1.10 倍" in item.content
    assert "历史分位 75.0%" in item.content


async def test_evidence_toolbox_exposes_and_dispatches_extra_providers():
    from evidence.tools import EvidenceToolbox
    from evidence.bundle import EvidenceItem, TRUST_FILED
    from evidence.providers import EvidenceOutcome

    class _FakeQuote:
        async def fetch(self, targets):
            return {"items": [{
                "market": "A_SHARE", "secid": "1.601318", "currency": "CNY",
                "last": "53.69", "pe": "9.85", "pb": "0.93", "dividendYield": "4.8",
                "asOf": "2026-12-18T15:00:00+08:00", "source": "TENCENT",
            }]}

    class _FakeValHist:
        async def fetch(self, market, secid, years=5):
            return {"items": [{"tradeDate": "2026-12-18", "peTtm": "9.85", "pbMrq": "0.93"}]}

    class _FakeAnn:
        async def gather(self, task):
            return EvidenceOutcome([
                EvidenceItem("ann-1", "ANNOUNCEMENT", TRUST_FILED, "董事会决议公告",
                             "中国平安公告", "A_SHARE", "1.601318",
                             url="https://data.eastmoney.com/notices/detail/601318/1.html",
                             as_of="2026-12-17")
            ], {"hits": 1})

    toolbox = EvidenceToolbox(
        quote_provider=_FakeQuote(),
        valuation_history_provider=_FakeValHist(),
        announcement_provider=_FakeAnn(),
    )
    names = {s["function"]["name"] for s in toolbox.specs()}
    assert {"quote_snapshot", "valuation_history", "announcements"}.issubset(names)

    task = {"market": "A_SHARE", "secid": "1.601318", "stockName": "中国平安"}
    q_items, _ = await toolbox.dispatch("quote_snapshot", task, {})
    v_items, _ = await toolbox.dispatch("valuation_history", task, {})
    a_items, _ = await toolbox.dispatch("announcements", task, {})

    assert len(q_items) == 1 and "市盈率(PE)=9.85" in q_items[0].content
    assert len(v_items) == 1 and v_items[0].source_type == "VALUATION_HISTORY"
    assert len(a_items) == 1 and a_items[0].title == "董事会决议公告"


async def test_multi_agent_unlimited_mode_sends_none_and_skips_budget_cutoff():
    seen_max_tokens: list[tuple[str, int | None]] = []

    class _HugeTokenLLM(_FakeLLM):
        async def chat(self, messages, *, tools=None, **kwargs):
            system = str(messages[0].get("content") or "")
            label = "moderator" if (tools is None and "仲裁" in system) else "worker"
            seen_max_tokens.append((label, kwargs.get("max_tokens")))
            resp = await super().chat(messages, tools=tools, **kwargs)
            return LLMResponse(
                content=resp.content,
                tool_calls=resp.tool_calls,
                prompt_tokens=50000,
                completion_tokens=10000,
                model=resp.model,
            )

    runner = MultiAgentResearchRunner(
        _HugeTokenLLM(),
        _FakeToolbox(),
        max_tokens_per_round=0,
        worker_synthesis_max_tokens=0,
        moderator_max_tokens=0,
        token_budget_per_worker=0,
    )
    result = await runner.run(_task())

    assert seen_max_tokens
    assert all(cap is None for _, cap in seen_max_tokens)
    for role in result["agentTrace"]["roles"]:
        assert role.get("stopReason") != "token_budget"
    assert result["agentTrace"]["budget"]["tokenBudgetPerWorker"] == 0
    assert result["agentTrace"]["budget"]["moderatorMaxTokens"] is None
    assert result["agentTrace"]["budget"]["workerMaxTokens"] is None


def test_config_reads_configurable_max_tokens(monkeypatch):
    from core import config

    monkeypatch.setenv("LLM_REPORT_MAX_TOKENS", "16384")
    monkeypatch.setenv("LLM_WORKER_MAX_TOKENS", "0")
    loaded = config._build()
    assert loaded.llm_report_max_tokens == 16384
    assert loaded.llm_worker_max_tokens is None

    monkeypatch.setenv("LLM_REPORT_MAX_TOKENS", "0")
    loaded_unlimited = config._build()
    assert loaded_unlimited.llm_report_max_tokens is None


def test_llm_client_payload_omits_max_tokens_when_none_or_zero():
    from core.llm_client import LLMClient

    client = LLMClient(api_base="https://example.com/v1", api_key="k", model="m")
    messages = [{"role": "user", "content": "hi"}]
    p_none = client._payload(messages, streaming=False, temperature=0.2,
                             web_search=False, thinking=False, max_tokens=None)
    p_zero = client._payload(messages, streaming=False, temperature=0.2,
                             web_search=False, thinking=False, max_tokens=0)
    p_pos = client._payload(messages, streaming=False, temperature=0.2,
                            web_search=False, thinking=False, max_tokens=8192)
    assert "max_tokens" not in p_none
    assert "max_tokens" not in p_zero
    assert p_pos["max_tokens"] == 8192


async def test_valuation_history_provider_supports_real_pb_field_name():
    from evidence.providers import ValuationHistoryEvidenceProvider

    class _RealShapeValHist:
        async def fetch(self, market, secid, years=5):
            return {
                "market": market,
                "secid": secid,
                "items": [
                    {"tradeDate": "2026-12-18", "peTtm": "9.86", "pb": "0.93"},
                    {"tradeDate": "2025-12-18", "peTtm": "8.00", "pb": "0.80"},
                    {"tradeDate": "2024-12-18", "peTtm": "10.00", "pb": "1.10"},
                    {"tradeDate": "2023-12-18", "peTtm": "12.00", "pb": "1.30"},
                ],
            }

    outcome = await ValuationHistoryEvidenceProvider(_RealShapeValHist(), years=5).gather(
        {"market": "A_SHARE", "secid": "1.601318", "stockName": "中国平安"}
    )
    assert len(outcome.items) == 1
    content = outcome.items[0].content
    assert "PB(MRQ)：当前 0.93 倍" in content
    assert "近5年区间 0.80~1.30 倍" in content
    assert "历史分位 50.0%" in content


async def test_dividend_evidence_provider_calculates_annual_payout_and_toolbox_dispatches():
    from evidence.providers import DividendEvidenceProvider
    from evidence.tools import EvidenceToolbox

    payload = {
        "result": {
            "data": [
                {
                    "REPORT_DATE": "2026-06-30 00:00:00",
                    "IMPL_PLAN_PROFILE": "10派9.80元(含税)",
                    "PRETAX_BONUS_RMB": 9.8,
                    "EX_DIVIDEND_DATE": "2026-09-10 00:00:00",
                    "PLAN_NOTICE_DATE": "2026-08-21 00:00:00",
                    "ASSIGN_PROGRESS": "实施分配",
                    "BASIC_EPS": 3.5,
                },
                {
                    "REPORT_DATE": "2025-12-31 00:00:00",
                    "IMPL_PLAN_PROFILE": "10派17.50元(含税)",
                    "PRETAX_BONUS_RMB": 17.5,
                    "EX_DIVIDEND_DATE": "2026-06-10 00:00:00",
                    "PLAN_NOTICE_DATE": "2026-03-27 00:00:00",
                    "ASSIGN_PROGRESS": "实施分配",
                    "BASIC_EPS": 7.0,
                },
                {
                    "REPORT_DATE": "2025-06-30 00:00:00",
                    "IMPL_PLAN_PROFILE": "10派9.50元(含税)",
                    "PRETAX_BONUS_RMB": 9.5,
                    "EX_DIVIDEND_DATE": "2025-10-24 00:00:00",
                    "PLAN_NOTICE_DATE": "2025-08-27 00:00:00",
                    "ASSIGN_PROGRESS": "实施分配",
                    "BASIC_EPS": 4.0,
                },
            ]
        }
    }

    async def fake_get(url: str) -> str:
        assert "datacenter-web.eastmoney.com" in url
        assert "RPT_SHAREBONUS_DET" in url
        return json.dumps(payload, ensure_ascii=False)

    provider = DividendEvidenceProvider(http_get=fake_get, limit=8)
    toolbox = EvidenceToolbox(dividend_provider=provider)
    names = {s["function"]["name"] for s in toolbox.specs()}
    assert "dividend_history" in names

    items, detail = await toolbox.dispatch(
        "dividend_history",
        {"market": "A_SHARE", "secid": "1.601318", "stockName": "中国平安"},
        {},
    )
    assert detail["hits"] == 1
    assert len(items) == 1
    assert items[0].source_type == "DIVIDEND"
    # 2025 annual DPS = (17.5 + 9.5)/10 = 2.7; payout = 2.7 / 7.0 * 100 = 38.6%
    assert "2025年度每股税前分红合计 2.7 元" in items[0].content
    assert "现金分红率约 38.6%" in items[0].content


async def test_multi_agent_conflicts_ignore_external_web_scrape_dates():
    class _ConflictToolbox(_FakeToolbox):
        async def dispatch(self, name, task, args):
            if name == "financial_snapshot":
                return [EvidenceItem(
                    "c-fin", "FUNDAMENTALS", TRUST_FILED, "财报",
                    "2026-09-30(Q3)：营业收入=7281.34亿元，归母净利润=966.45亿元，EPS(元)=5.55",
                    "A_SHARE", "1.601318", as_of="2026-09-30")], {"hits": 1}
            if name == "web_search":
                return [EvidenceItem(
                    "c-web", "EXTERNAL_WEB", TRUST_EXTERNAL, "新闻",
                    "分析师预计全年营业收入 9800 亿元，EPS 8.64 元",
                    "A_SHARE", "1.601318", as_of="2026-12-20")], {"hits": 1}
            return await super().dispatch(name, task, args)

    result = await MultiAgentResearchRunner(_FakeLLM(), _ConflictToolbox()).run(_task())
    assert result["agentTrace"]["ledger"]["conflicts"] == []


async def test_remaining_team_gaps_filters_cross_role_duplicates_and_keeps_true_gaps():
    from agent.multi_agent import EvidenceLedger, _remaining_team_gaps

    ledger = EvidenceLedger()
    ledger.add([
        EvidenceItem("v1", "VALUATION_HISTORY", TRUST_FILED, "估值分位", "PE 87% PB 31%",
                     "A_SHARE", "1.601318", as_of="2026-12-18"),
        EvidenceItem("q1", "QUOTE", TRUST_FILED, "行情", "现价=53.69，股息率(%)=5.08",
                     "A_SHARE", "1.601318", as_of="2026-12-18"),
        EvidenceItem("d1", "DIVIDEND", TRUST_FILED, "分红", "2025年度每股税前分红合计 2.7 元",
                     "A_SHARE", "1.601318", as_of="2026-06-30"),
        EvidenceItem("f1", "FUNDAMENTALS", TRUST_FILED, "财报", "营业收入=7281亿元",
                     "A_SHARE", "1.601318", as_of="2026-09-30"),
    ])
    findings = [
        {"role": "financial", "gaps": [
            "当前PE/PB、股息率及5年历史双分位未提供",
            "内部知识库返回0条，无可用文档",
            "2026Q3单季净利-93.74%的具体归因未披露",
        ]},
        {"role": "risk", "gaps": [
            "历年分红方案与分红率缺失",
            "缺偿付能力充足率等核心风险指标",
        ]},
        {"role": "valuation", "gaps": [
            "同业可比公司PE/PB/股息率横向锚定未取得",
        ]},
    ]
    remaining = _remaining_team_gaps(findings, ledger)
    assert remaining == [
        "2026Q3单季净利-93.74%的具体归因未披露",
        "缺偿付能力充足率等核心风险指标",
        "同业可比公司PE/PB/股息率横向锚定未取得",
    ]


async def test_multi_agent_records_configurable_tool_timeout_and_remaining_gaps():
    runner = MultiAgentResearchRunner(_FakeLLM(), _FakeToolbox(), tool_timeout_seconds=18.5)
    result = await runner.run(_task())
    assert result["agentTrace"]["budget"]["toolTimeoutSeconds"] == 18.5
    assert isinstance(result["agentTrace"]["arbitration"]["remainingGaps"], list)
    assert result["agentTrace"]["arbitration"]["remainingGapsSource"] == "fallback"


async def test_phase0_prefetch_caches_shared_baseline_and_keeps_uncited_drop_contract():
    class _CountingToolbox(_FakeToolbox):
        def __init__(self):
            self.counts: dict[str, int] = {}

        async def dispatch(self, name, task, args):
            self.counts[name] = self.counts.get(name, 0) + 1
            return await super().dispatch(name, task, args)

    toolbox = _CountingToolbox()
    llm = _FakeLLM(uncited_risk=True)
    result = await MultiAgentResearchRunner(llm, toolbox).run(_task())

    # financial_snapshot is prefetched once in Phase 0; financial worker hits cache without re-dispatching
    assert toolbox.counts.get("financial_snapshot") == 1
    assert result["agentTrace"]["prefetch"]["tools"] == ["financial_snapshot"]
    assert result["agentTrace"]["prefetch"]["items"] == 1
    # Uncited risk worker is still dropped despite baseline evidence existing in prompt
    assert result["status"] == "PARTIAL_DEGRADED"
    assert "risk" in result["agentTrace"]["arbitration"]["droppedRoles"]


async def test_moderator_team_gaps_tag_is_extracted_sanitized_and_stripped_from_report():
    class _GapsModeratorLLM(_FakeLLM):
        async def chat(self, messages, *, tools=None, **kwargs):
            if tools is None and "仲裁" in messages[0]["content"]:
                return LLMResponse(
                    content=(
                        "## 核心结论与投资画像\n营收稳健 [c-fin]。\n\n"
                        "## 关键待跟踪指标与证据边界\n详见缺口提示。\n"
                        '<team_gaps>["内部知识库（rag_search）返回 0 条，未能取得公司原始财报/公告切片，'
                        '未取得2026年三季报附注中资产减值17.1亿元构成明细",'
                        '"消费税转嫁协商最新进展尚未披露"]</team_gaps>'
                    ),
                    prompt_tokens=40, completion_tokens=50, model="stub-mod",
                )
            return await super().chat(messages, tools=tools, **kwargs)

    result = await MultiAgentResearchRunner(_GapsModeratorLLM(), _FakeToolbox()).run(_task())
    assert "<team_gaps>" not in result["reportMarkdown"]
    assert "</team_gaps>" not in result["reportMarkdown"]
    assert result["agentTrace"]["arbitration"]["remainingGapsSource"] == "moderator"
    gaps = result["agentTrace"]["arbitration"]["remainingGaps"]
    assert gaps == [
        "未取得2026年三季报附注中资产减值17.1亿元构成明细",
        "消费税转嫁协商最新进展尚未披露",
    ]
    assert all("rag_search" not in g for g in gaps)


async def test_moderator_truncated_team_gaps_tag_is_stripped_and_falls_back():
    class _TruncatedGapsModeratorLLM(_FakeLLM):
        async def chat(self, messages, *, tools=None, **kwargs):
            if tools is None and "仲裁" in messages[0]["content"]:
                return LLMResponse(
                    content="## 核心结论与投资画像\n营收稳健 [c-fin]。\n<team_gaps>[\"截断了",
                    prompt_tokens=20, completion_tokens=20, model="stub-mod",
                )
            return await super().chat(messages, tools=tools, **kwargs)

    result = await MultiAgentResearchRunner(_TruncatedGapsModeratorLLM(), _FakeToolbox()).run(_task())
    assert "<team_gaps>" not in result["reportMarkdown"]
    assert result["agentTrace"]["arbitration"]["remainingGapsSource"] == "fallback"


def test_remaining_team_gaps_filters_covered_details_segments_and_internal_terms():
    from agent.multi_agent import EvidenceLedger, _remaining_team_gaps

    ledger = EvidenceLedger()
    ledger.add([
        EvidenceItem("fd1", "FINANCIAL_DETAILS", TRUST_FILED, "三表明细", "应收存货合同负债",
                     "A_SHARE", "0.300750", as_of="2026-09-30"),
        EvidenceItem("sg1", "SEGMENT_BREAKDOWN", TRUST_FILED, "主营构成", "动力电池毛利率20.63%",
                     "A_SHARE", "0.300750", as_of="2026-06-30"),
    ])
    findings = [
        {"role": "financial", "gaps": [
            "缺少分产品/分地区收入与毛利率拆分",
            "缺少2026年三季报应收账款、存货、合同负债明细",
            "内部知识库（rag_search）返回 0 条，未能取得公司原始财报/公告切片，未取得资产减值17.1亿元的构成明细",
        ]},
    ]
    remaining = _remaining_team_gaps(findings, ledger)
    assert remaining == ["未取得资产减值17.1亿元的构成明细"]


async def test_phase0_warms_up_filing_sync_and_degrades_on_sync_error():
    calls: list[tuple[str, str]] = []

    class _FakeSync:
        async def ensure_synced(self, *, market, secid, stock_name, **kwargs):
            calls.append((market, secid))
            return {"ingestedCount": 2, "alreadySynced": False}

    runner = MultiAgentResearchRunner(_FakeLLM(), _FakeToolbox(), filing_sync=_FakeSync())
    result = await runner.run(_task())
    assert calls == [("A_SHARE", "1.600519")]
    assert result["agentTrace"]["prefetch"]["ragSynced"] == 2
    assert result["status"] == "SUCCEEDED"

    class _BrokenSync:
        async def ensure_synced(self, **_kwargs):
            raise RuntimeError("cninfo down")

    degraded_runner = MultiAgentResearchRunner(_FakeLLM(), _FakeToolbox(), filing_sync=_BrokenSync())
    ok_result = await degraded_runner.run(_task())
    assert ok_result["status"] == "SUCCEEDED"
    assert ok_result["agentTrace"]["prefetch"]["ragSynced"] == 0
