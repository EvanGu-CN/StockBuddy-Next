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
                tool = "web_search"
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

    assert "web_search" not in financial.tools
    assert "financial_snapshot" not in risk.tools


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
    assert runner._max_tool_calls == 3
    assert runner._token_budget_per_worker == 4200
    assert runner._overall_timeout == 60.0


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
