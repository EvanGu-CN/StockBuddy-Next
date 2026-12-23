"""真正的多 Agent 投研：3 个独立 Worker + 1 个仲裁 Agent。

与四视角（N-03）的区别：

* 每个 Worker 有**自己的 system prompt、工具白名单和 LLM 调用**，并行取证；
* 所有工具结果进入共享 ``EvidenceLedger``，去重并按可信度排序；
* Worker 只提交结构化 finding（summary / citations / gaps），不直接写最终报告；
* 仲裁 Agent 只能使用已校验的 finding 与证据引用，最后合成报告；
* 每个 Agent 的轮数、工具、token、耗时与引用都写入 ``agentTrace``。

边界：单 Worker 最多 2 轮 / 2 次工具调用，全局 token 与 deadline 都有硬上限；
某个 Worker 失败只降级该角色，全部没有证据才 ``EVIDENCE_INSUFFICIENT``。
"""
from __future__ import annotations

import asyncio
import json
import re
import time
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

from core.llm_router import bind_llm_route
from evidence.bundle import EvidenceItem
from rag.freshness import detect_conflicts

TOOL_TIMEOUT_SECONDS = 15.0
MAX_EXCERPT_CHARS = 320


@dataclass(frozen=True)
class AgentRole:
    key: str
    title: str
    focus: str
    query_hint: str
    tools: tuple[str, ...]


PREFETCH_TOOLS: tuple[str, ...] = (
    "financial_snapshot",
    "financial_details",
    "segment_breakdown",
    "quote_snapshot",
    "announcements",
)

ROLES: tuple[AgentRole, ...] = (
    AgentRole(
        key="financial",
        title="财务 Agent",
        focus=(
            "分析多期已披露财务表现与盈利质量：2年营收/归母净利润/扣非净利走势、单季同比与环比拐点、"
            "毛利率/净利率、ROE/EPS/每股净资产变化、主营构成（分产品/分地区收入与毛利率拆分，"
            "明确区分中报/年报披露口径与季报不强制披露分部毛利率的制度差异）、营运资金（应收/存货/合同负债/应付）"
            "对经营现金流与现金含量的影响、自由现金流与资本开支、有息负债与现金短债比、资产/信用减值与研发费用、"
            "行业核心指标（如寿险NBV/NBV率/净投资收益率）以及历年现金分红方案与分红率；"
            "若内部文档为空且仍需核查附注级归因（如减值构成或业绩说明会口径），可做 1~2 次精准 web_search。"
        ),
        query_hint="营业收入 毛利率 减值 营运资金 业绩说明",
        tools=(
            "financial_snapshot",
            "financial_details",
            "segment_breakdown",
            "dividend_history",
            "announcements",
            "rag_search",
            "web_search",
        ),
    ),
    AgentRole(
        key="risk",
        title="风险 Agent",
        focus=(
            "识别真实经营、资产质量、行业周期、治理与合规风险：直接利用已预取的三表明细"
            "（有息负债、现金短债比、应收账款、存货、资产/信用减值、经营与自由现金流）与官方公告列表；"
            "第1轮调用一次 rag_search，若内部文档为空，把工具预算集中在 2 次不同主题的精准 web_search"
            "（① 资产减值构成/分业务下行/客户与行业周期风险；② 监管处罚/问询/诉讼合规核查），"
            "必要时用 fetch_url 核对白名单原文。"
        ),
        query_hint="减值 问询 处罚 诉讼 风险",
        tools=("announcements", "financial_details", "rag_search", "web_search", "fetch_url"),
    ),
    AgentRole(
        key="valuation",
        title="估值 Agent",
        focus=(
            "建立定量估值锚点：结合已预取的 quote_snapshot（现价/PE/PB/股息率/总市值）与三表明细"
            "（自由现金流、有息负债），并发读取 valuation_history（近5年PE与PB双分位/中位数）与"
            "dividend_history（历年现金分红与年度分红率），评估 PB-ROE、自由现金流与股息安全边际；"
            "再用 web_search 检索同业可比公司 PE/PB/股息率完成横向估值锚定。严禁混淆 A/H 实体，严禁输出买卖价或目标价。"
        ),
        query_hint="同业 可比 PE PB 股息率 估值",
        tools=(
            "quote_snapshot",
            "valuation_history",
            "dividend_history",
            "financial_snapshot",
            "financial_details",
            "rag_search",
            "web_search",
        ),
    ),
)


@dataclass
class EvidenceLedger:
    """共享证据账本：同一 chunk_uid 只保留可信度更高的一份。"""

    items: dict[str, EvidenceItem] = field(default_factory=dict)

    def add(self, items: list[Any]) -> None:
        for item in items or []:
            uid = str(getattr(item, "chunk_uid", "") or "")
            if not uid:
                continue
            existing = self.items.get(uid)
            if existing is None or getattr(item, "trust_rank", 99) < getattr(existing, "trust_rank", 99):
                self.items[uid] = item

    def get(self, uid: str) -> EvidenceItem | None:
        return self.items.get(uid)

    def ordered(self) -> list[EvidenceItem]:
        return sorted(self.items.values(), key=lambda item: (getattr(item, "trust_rank", 99),
                                                            -(len(item.content or ""))))

    def source_counts(self) -> dict[str, int]:
        counts: dict[str, int] = {}
        for item in self.items.values():
            counts[item.source_type] = counts.get(item.source_type, 0) + 1
        return counts


def _normalize_max_tokens(value: int | None) -> int | None:
    """Return ``None`` when uncapped (``None`` or ``<= 0``), else floor at 200."""
    if value is None or int(value) <= 0:
        return None
    return max(200, int(value))


class MultiAgentResearchRunner:
    def __init__(self, llm: Any, toolbox: Any, *,
                 max_rounds: int = 3,
                 max_tool_calls_per_worker: int = 5,
                 max_tokens_per_round: int | None = 4096,
                 worker_synthesis_max_tokens: int | None = 4096,
                 moderator_max_tokens: int | None = 8192,
                 token_budget_per_worker: int = 24000,
                 tool_timeout_seconds: float = TOOL_TIMEOUT_SECONDS,
                 overall_timeout_seconds: float = 180.0,
                 filing_sync: Any = None,
                 clock: Callable[[], int] | None = None) -> None:
        self._llm = llm
        self._toolbox = toolbox
        self._max_rounds = max(1, int(max_rounds))
        self._max_tool_calls = max(1, int(max_tool_calls_per_worker))
        self._max_tokens_per_round = _normalize_max_tokens(max_tokens_per_round)
        self._worker_synthesis_max_tokens = _normalize_max_tokens(worker_synthesis_max_tokens)
        self._moderator_max_tokens = _normalize_max_tokens(moderator_max_tokens)
        raw_budget = int(token_budget_per_worker)
        self._token_budget_per_worker = 0 if raw_budget <= 0 else max(800, raw_budget)
        self._tool_timeout = max(2.0, float(tool_timeout_seconds))
        self._overall_timeout = max(5.0, float(overall_timeout_seconds))
        self._filing_sync = filing_sync
        self._clock = clock or (lambda: int(time.time() * 1000))

    async def run(self, task: dict[str, Any],
                  cancel_check: Callable[[str], Awaitable[bool]] | None = None) -> dict[str, Any]:
        started = time.perf_counter()
        market = str(task.get("market") or "")
        secid = str(task.get("secid") or "")
        stock_name = str(task.get("stockName") or "")
        question = str(task.get("question") or f"请对 {stock_name} 做多 Agent 深度投研").strip()
        deadline = self._deadline_ms(task)
        ledger = EvidenceLedger()

        async def cancelled() -> bool:
            return bool(await cancel_check()) if cancel_check else False

        baseline_items, prefetch_cache, prefetch_trace = await self._prefetch_baseline(task, ledger)

        results = await asyncio.gather(*[
            self._run_worker(
                role, task, question, ledger, deadline, cancelled,
                baseline_items=baseline_items,
                prefetch_cache=prefetch_cache,
            )
            for role in ROLES
        ], return_exceptions=True)

        findings: list[dict[str, Any]] = []
        for role, result in zip(ROLES, results):
            if isinstance(result, Exception):
                findings.append({
                    "role": role.key, "title": role.title, "status": "ERROR",
                    "summary": "", "citations": [], "gaps": [type(result).__name__],
                    "rounds": 0, "toolCalls": 0, "promptTokens": 0, "completionTokens": 0,
                    "elapsedMs": 0, "steps": [],
                })
            else:
                findings.append(result)

        moderator = await self._moderate(task, question, findings, ledger, deadline, cancelled)
        supported = [finding for finding in findings
                     if finding.get("citations") and finding.get("summary")]
        dropped = [finding["role"] for finding in findings
                   if not finding.get("citations") or not finding.get("summary")]

        conflicts = _financial_conflicts(ledger)

        report = moderator.pop("report")
        appendix = self._evidence_appendix(supported, ledger)
        report = f"{report.rstrip()}\n\n{appendix}" if report.strip() else appendix

        used_items = [ledger.get(uid) for finding in supported for uid in finding["citations"]]
        used_items = [item for item in used_items if item is not None]
        unique_used: list[EvidenceItem] = []
        seen: set[str] = set()
        for item in used_items:
            if item.chunk_uid not in seen:
                seen.add(item.chunk_uid)
                unique_used.append(item)

        citations = [{
            "chunk_uid": item.chunk_uid,
            "page_no": None,
            "section_path": getattr(item, "title", None) or item.source_type,
            "title": _friendly_citation_title(item),
            "source_type": item.source_type,
            "as_of": item.as_of,
            "url": item.url,
            "snippet": " ".join(str(item.content or "").split())[:260],
        } for item in unique_used]
        total_tokens = sum(int(finding.get("promptTokens", 0)) + int(finding.get("completionTokens", 0))
                           for finding in findings) + moderator["promptTokens"] + moderator["completionTokens"]
        status = "SUCCEEDED"
        error_code: str | None = None
        error_message: str | None = None
        if not supported:
            status = "PARTIAL_DEGRADED"
            error_code = "EVIDENCE_INSUFFICIENT"
            error_message = "所有 Worker 都没有取到可引用证据"
        elif len(supported) < len(ROLES):
            status = "PARTIAL_DEGRADED"
            error_code = "MULTI_AGENT_PARTIAL"
            error_message = f"{len(ROLES) - len(supported)} 个 Worker 未产出可引用结论"

        moderator_gaps = moderator.pop("remainingGaps", None)
        if not moderator["trace"].get("fallback") and isinstance(moderator_gaps, list):
            remaining_gaps = _sanitize_team_gaps(moderator_gaps, max_items=3)
            remaining_gaps_source = "moderator"
        else:
            remaining_gaps = _remaining_team_gaps(findings, ledger)
            remaining_gaps_source = "fallback"

        trace = {
            "mode": "MULTI_AGENT",
            "prefetch": prefetch_trace,
            "roles": findings + [moderator["trace"]],
            "ledger": {
                "total": len(ledger.items),
                "used": len(unique_used),
                "sources": ledger.source_counts(),
                "conflicts": conflicts,
            },
            "arbitration": {
                "supportedRoles": [finding["role"] for finding in supported],
                "droppedRoles": dropped,
                "invalidCitations": moderator.get("invalidCitations", 0),
                "uncitedFindings": len(dropped),
                "remainingGaps": remaining_gaps,
                "remainingGapsSource": remaining_gaps_source,
            },
            "budget": {
                "maxWorkers": len(ROLES),
                "maxRounds": self._max_rounds,
                "maxToolCallsPerWorker": self._max_tool_calls,
                "tokenBudgetPerWorker": self._token_budget_per_worker,
                "toolTimeoutSeconds": self._tool_timeout,
                "workerMaxTokens": self._max_tokens_per_round,
                "moderatorMaxTokens": self._moderator_max_tokens,
                "overallTimeoutSeconds": self._overall_timeout,
            },
            "elapsedMs": int((time.perf_counter() - started) * 1000),
        }
        return {
            "status": status,
            "errorCode": error_code,
            "errorMessage": error_message,
            "reportMarkdown": report,
            "citations": citations,
            "agentTrace": trace,
            "toolStepsUsed": sum(int(finding.get("toolCalls", 0)) for finding in findings),
            "promptTokens": sum(int(finding.get("promptTokens", 0)) for finding in findings)
            + int(moderator["promptTokens"]),
            "completionTokens": sum(int(finding.get("completionTokens", 0)) for finding in findings)
            + int(moderator["completionTokens"]),
            "modelUsed": moderator.get("model") or next(
                (finding.get("model") for finding in findings if finding.get("model")), ""),
            "totalTokens": total_tokens,
        }

    async def _prefetch_baseline(
        self, task: dict[str, Any], ledger: EvidenceLedger
    ) -> tuple[list[EvidenceItem], dict[str, tuple[list[EvidenceItem], dict[str, Any]]], dict[str, Any]]:
        """Phase 0 deterministic prefetch: pull shared structured evidence and warm up official RAG."""
        started = time.perf_counter()
        available = {
            str((spec.get("function") or {}).get("name") or "")
            for spec in self._toolbox.specs()
        }
        to_prefetch = [name for name in PREFETCH_TOOLS if name in available]
        market = str(task.get("market") or "").strip()
        secid = str(task.get("secid") or "").strip()
        stock_name = str(task.get("stockName") or "").strip()
        should_sync = self._filing_sync is not None and bool(market and secid)

        if not to_prefetch and not should_sync:
            return [], {}, {"tools": [], "items": 0, "ragSynced": 0, "elapsedMs": 0}

        async def _call_one(tool_name: str) -> tuple[str, list[EvidenceItem], dict[str, Any]]:
            try:
                items, detail = await asyncio.wait_for(
                    self._toolbox.dispatch(tool_name, task, {}), timeout=self._tool_timeout
                )
                return tool_name, list(items or []), dict(detail or {})
            except Exception as exc:  # noqa: BLE001 - single prefetch fault must not abort team
                return tool_name, [], {"error": type(exc).__name__}

        async def _warm_rag() -> dict[str, Any]:
            if not should_sync:
                return {}
            try:
                result = await self._filing_sync.ensure_synced(
                    market=market,
                    secid=secid,
                    stock_name=stock_name or secid,
                    max_docs=2,
                    max_pages=30,
                    timeout_seconds=15.0,
                )
                return result if isinstance(result, dict) else {}
            except Exception:  # noqa: BLE001 - RAG warm-up must never abort research
                return {"ingestedCount": 0, "error": "sync_error"}

        outcomes, sync_res = await asyncio.gather(
            asyncio.gather(*[_call_one(name) for name in to_prefetch]),
            _warm_rag(),
        )
        baseline_items: list[EvidenceItem] = []
        cache: dict[str, tuple[list[EvidenceItem], dict[str, Any]]] = {}
        succeeded_tools: list[str] = []
        seen_uids: set[str] = set()
        for tool_name, items, detail in outcomes:
            if not items or detail.get("error"):
                continue
            cache[tool_name] = (items, detail)
            succeeded_tools.append(tool_name)
            ledger.add(items)
            for item in items:
                uid = str(getattr(item, "chunk_uid", "") or "")
                if uid and uid not in seen_uids:
                    seen_uids.add(uid)
                    baseline_items.append(item)
        prefetch_trace: dict[str, Any] = {
            "tools": succeeded_tools,
            "items": len(baseline_items),
            "ragSynced": int(sync_res.get("ingestedCount") or 0),
            "elapsedMs": int((time.perf_counter() - started) * 1000),
        }
        if sync_res.get("alreadySynced"):
            prefetch_trace["ragAlreadyReady"] = True
        return baseline_items, cache, prefetch_trace

    async def _run_worker(self, role: AgentRole, task: dict[str, Any], question: str,
                          ledger: EvidenceLedger, deadline: int,
                          cancel_check: Callable[[], Awaitable[bool]],
                          baseline_items: list[EvidenceItem] | None = None,
                          prefetch_cache: dict[str, tuple[list[EvidenceItem], dict[str, Any]]] | None = None) -> dict[str, Any]:
        started = time.perf_counter()
        baseline = list(baseline_items or [])
        cache = prefetch_cache or {}
        trace: dict[str, Any] = {
            "role": role.key, "title": role.title, "status": "OK", "summary": "",
            "citations": [], "gaps": [], "rounds": 0, "toolCalls": 0,
            "promptTokens": 0, "completionTokens": 0, "elapsedMs": 0,
            "steps": [], "model": "", "fallback": False,
        }
        specs = [spec for spec in self._toolbox.specs()
                 if str((spec.get("function") or {}).get("name") or "") in role.tools]
        messages = [
            {"role": "system", "content": self._worker_system(role)},
            {"role": "user", "content": self._worker_user(role, task, question, baseline)},
        ]
        collected: list[Any] = []
        last_content = ""
        empty_rag_seen = False

        for round_no in range(1, self._max_rounds + 1):
            if await cancel_check():
                trace.update(status="CANCELLED")
                break
            if self._clock() >= deadline:
                trace.update(status="DEGRADED", stopReason="deadline")
                break
            if (self._token_budget_per_worker > 0
                    and trace["promptTokens"] + trace["completionTokens"] >= self._token_budget_per_worker):
                trace.update(status="DEGRADED", stopReason="token_budget")
                break
            try:
                response = await bind_llm_route(self._llm, "fast").chat(
                    messages, tools=specs, tool_choice="auto", temperature=0.2,
                    thinking=False, disable_thinking=True, deadline_epoch_ms=deadline,
                    max_tokens=self._max_tokens_per_round,
                )
            except Exception as exc:  # noqa: BLE001 - one worker must not abort the team
                trace.update(status="ERROR", stopReason=f"llm:{type(exc).__name__}")
                trace["gaps"].append(f"LLM 调用失败：{type(exc).__name__}")
                break

            trace["rounds"] = round_no
            trace["promptTokens"] += int(getattr(response, "prompt_tokens", 0) or 0)
            trace["completionTokens"] += int(getattr(response, "completion_tokens", 0) or 0)
            trace["model"] = str(getattr(response, "model", "") or trace["model"])
            last_content = str(getattr(response, "content", "") or "").strip()
            calls = [call for call in (getattr(response, "tool_calls", None) or [])
                     if isinstance(call, dict)]
            if not calls:
                break

            remaining_calls = self._max_tool_calls - trace["toolCalls"]
            if remaining_calls <= 0:
                trace["stopReason"] = "tool_call_limit"
                break
            handled_calls = calls[:remaining_calls]
            messages.append({"role": "assistant", "content": last_content,
                             "tool_calls": handled_calls})
            for call in handled_calls:
                trace["toolCalls"] += 1
                function = call.get("function") or {}
                name = str(function.get("name") or "")
                call_id = str(call.get("id") or f"{name}-{trace['toolCalls']}")
                step: dict[str, Any] = {
                    "round": round_no, "tool": name or "(empty)", "status": "OK",
                    "items": 0, "elapsedMs": 0,
                }
                if name not in role.tools:
                    step.update(status="BLOCKED", error="tool not allowed for this role")
                    trace["steps"].append(step)
                    messages.append({"role": "tool", "tool_call_id": call_id,
                                     "content": json.dumps({"error": "tool not allowed"},
                                                           ensure_ascii=False)})
                    continue
                try:
                    arguments = self._parse_arguments(function.get("arguments"))
                except ValueError as exc:
                    step.update(status="ERROR", error=f"bad_arguments:{exc}")
                    trace["steps"].append(step)
                    messages.append({"role": "tool", "tool_call_id": call_id,
                                     "content": json.dumps({"error": "invalid arguments"},
                                                           ensure_ascii=False)})
                    continue
                if arguments.get("query"):
                    step["query"] = str(arguments["query"])[:120]
                if name == "rag_search" and empty_rag_seen:
                    step.update(status="SKIPPED", error="rag_empty_for_entity")
                    trace["steps"].append(step)
                    messages.append({
                        "role": "tool",
                        "tool_call_id": call_id,
                        "content": json.dumps({
                            "hits": 0,
                            "skipped": "rag_empty_for_entity",
                            "hint": "内部知识库暂无该标的文档，请勿再次调用 rag_search，请改用其他允许的工具或基于已有证据收口。",
                        }, ensure_ascii=False),
                    })
                    continue
                tool_started = time.perf_counter()
                try:
                    if name in cache:
                        items, detail = cache[name]
                        step["cached"] = True
                    else:
                        items, detail = await asyncio.wait_for(
                            self._toolbox.dispatch(name, task, arguments), timeout=self._tool_timeout)
                    step["elapsedMs"] = int((time.perf_counter() - tool_started) * 1000)
                    step["items"] = len(items)
                    if detail.get("error"):
                        step.update(status="ERROR", error=str(detail["error"])[:120])
                    elif detail.get("skipped"):
                        step.update(status="SKIPPED", error=str(detail["skipped"])[:120])
                    if name == "rag_search" and len(items) == 0 and step["status"] == "OK":
                        empty_rag_seen = True
                    ledger.add(items)
                    collected.extend(items)
                    messages.append({"role": "tool", "tool_call_id": call_id,
                                     "content": self._tool_message(items, detail)})
                except asyncio.TimeoutError:
                    step.update(status="TIMEOUT", elapsedMs=int((time.perf_counter() - tool_started) * 1000),
                                error=f"timeout>{self._tool_timeout:g}s")
                    messages.append({"role": "tool", "tool_call_id": call_id,
                                     "content": json.dumps({"error": "tool timeout"}, ensure_ascii=False)})
                except Exception as exc:  # noqa: BLE001 - tool fault is bounded
                    step.update(status="ERROR", elapsedMs=int((time.perf_counter() - tool_started) * 1000),
                                error=type(exc).__name__)
                    messages.append({"role": "tool", "tool_call_id": call_id,
                                     "content": json.dumps({"error": type(exc).__name__}, ensure_ascii=False)})
                trace["steps"].append(step)
            if trace["toolCalls"] >= self._max_tool_calls:
                break

        allowed_uids = (
            {item.chunk_uid for item in collected}
            | {item.chunk_uid for item in baseline}
        )
        summary, citations, gaps = self._parse_finding(last_content, allowed_uids)
        if (not citations or not summary) and allowed_uids and self._clock() < deadline:
            # 工具预算可能在一次响应里被同时用尽，必须再给模型一次「不带工具」的收口机会，
            # 否则会出现“证据已取到、但 Worker 没来得及输出 JSON”的假降级。
            synthesis = list(messages) + [{
                "role": "user",
                "content": "工具调用预算已用尽。请只基于上面的工具结果输出约定 JSON："
                           '{"summary":"...","citations":["chunk_uid"],"gaps":["..."]}，'
                           "不要调用工具，不要输出 Markdown 代码块。",
            }]
            try:
                response = await bind_llm_route(self._llm, "fast").chat(
                    synthesis, tools=None, temperature=0.1, thinking=False,
                    disable_thinking=True, deadline_epoch_ms=deadline,
                    max_tokens=self._worker_synthesis_max_tokens,
                )
                trace["promptTokens"] += int(getattr(response, "prompt_tokens", 0) or 0)
                trace["completionTokens"] += int(getattr(response, "completion_tokens", 0) or 0)
                trace["model"] = str(getattr(response, "model", "") or trace["model"])
                synthesis_text = str(getattr(response, "content", "") or "").strip()
                synthesis_summary, synthesis_citations, synthesis_gaps = self._parse_finding(
                    synthesis_text, allowed_uids)
                if synthesis_summary and synthesis_citations:
                    summary, citations, gaps = synthesis_summary, synthesis_citations, synthesis_gaps
            except Exception as exc:  # noqa: BLE001 - synthesis failure falls back to snippets
                trace["gaps"].append(f"收口失败：{type(exc).__name__}")

        if not citations or not summary:
            summary, citations = self._fallback_summary(role, collected)
            trace["fallback"] = True
            if trace["status"] == "OK":
                trace["status"] = "DEGRADED"
        trace.update(summary=summary[:12000], citations=citations[:16],
                     gaps=(gaps + [f"仅取到 {len(collected)} 条证据"])[:4] if not collected else gaps[:4])
        trace["elapsedMs"] = int((time.perf_counter() - started) * 1000)
        return trace

    async def _moderate(self, task: dict[str, Any], question: str, findings: list[dict[str, Any]],
                        ledger: EvidenceLedger, deadline: int,
                        cancel_check: Callable[[], Awaitable[bool]]) -> dict[str, Any]:
        started = time.perf_counter()
        supported = [finding for finding in findings if finding.get("citations") and finding.get("summary")]
        trace: dict[str, Any] = {
            "role": "moderator", "title": "仲裁 Agent", "status": "OK",
            "summary": "", "citations": [], "gaps": [], "rounds": 1 if supported else 0,
            "toolCalls": 0, "promptTokens": 0, "completionTokens": 0,
            "elapsedMs": 0, "steps": [], "model": "",
        }
        conflicts = _financial_conflicts(ledger)

        if not supported:
            trace.update(status="DEGRADED", summary="没有 Worker 产出可引用结论")
            trace["elapsedMs"] = int((time.perf_counter() - started) * 1000)
            return {"report": self._deterministic_report(task, question, findings, conflicts),
                    "trace": trace, "invalidCitations": 0, "promptTokens": 0,
                    "completionTokens": 0, "model": "", "remainingGaps": None}

        if await cancel_check():
            trace.update(status="CANCELLED")
            return {"report": self._deterministic_report(task, question, findings, conflicts),
                    "trace": trace, "invalidCitations": 0, "promptTokens": 0,
                    "completionTokens": 0, "model": "", "remainingGaps": None}

        ledger_uids = set(ledger.items)
        messages = [
            {"role": "system", "content": self._moderator_system()},
            {"role": "user", "content": self._moderator_user(question, supported, conflicts, ledger)},
        ]
        text = ""
        moderator_gaps: list[str] | None = None
        try:
            response = await bind_llm_route(self._llm, "strong").chat(
                messages, temperature=0.15, thinking=False, disable_thinking=True,
                deadline_epoch_ms=deadline, max_tokens=self._moderator_max_tokens,
            )
            trace["promptTokens"] = int(getattr(response, "prompt_tokens", 0) or 0)
            trace["completionTokens"] = int(getattr(response, "completion_tokens", 0) or 0)
            trace["model"] = str(getattr(response, "model", "") or "")
            raw_text = str(getattr(response, "content", "") or "").strip()
            raw_text, moderator_gaps = _extract_moderator_gaps(raw_text)
            text = _trim_dangling_citation(raw_text)
        except Exception as exc:  # noqa: BLE001 - moderator failure falls back to deterministic
            trace.update(status="DEGRADED", gaps=[f"仲裁 LLM 失败：{type(exc).__name__}"])

        invalid = 0
        valid = 0
        if text:
            text, valid, invalid = _normalize_and_audit_citations(text, ledger_uids)
        if not text or valid == 0:
            if text and trace["status"] == "OK":
                reason = ("仲裁输出缺少有效证据引用，已回退到确定性合成"
                          if invalid == 0
                          else "仲裁输出引用了不存在的证据，已回退到确定性合成")
                trace.update(status="DEGRADED", gaps=[reason])
            text = self._deterministic_report(task, question, findings, conflicts)
            trace["fallback"] = True
            moderator_gaps = None
        elif invalid > 0 and trace["status"] == "OK":
            trace.update(gaps=[f"已自动剔除 {invalid} 个无效引用标签"])

        trace.update(summary=text[:400],
                     citations=[uid for finding in supported for uid in finding["citations"]][:24])
        trace["elapsedMs"] = int((time.perf_counter() - started) * 1000)
        return {"report": text, "trace": trace, "invalidCitations": invalid,
                "promptTokens": trace["promptTokens"],
                "completionTokens": trace["completionTokens"], "model": trace["model"],
                "remainingGaps": moderator_gaps}

    # ------------------------------------------------------------------
    # prompt / parsing / report helpers
    # ------------------------------------------------------------------

    def _worker_system(self, role: AgentRole) -> str:
        return (
            f"你是「{role.title}」，专注视角：{role.focus}\n"
            f"你只能调用这些工具：{', '.join(role.tools)}；调用其他工具会被服务端拒绝。\n"
            "硬性规则：\n"
            "1. 只引用工具返回的精确 chunk_uid，格式 [uid]，禁止编造数字、日期、来源或公司事实；\n"
            "2. 把 85% 以上篇幅用于有信息增量的定量/定性分析（趋势对比、单季拐点、指标匹配、具体风险线索），"
            "不要在 summary 里大段重复道歉或罗列“未取得××数据”——缺失项精炼放进 gaps 字段；\n"
            "3. 禁止给出买入价、卖出价或目标价；\n"
            "4. 若 rag_search 返回 0 条，请勿重复检索，立刻切换其他允许工具（如 dividend_history / announcements / quote_snapshot / valuation_history / web_search）；"
            "仅记录**本角色职责范围内**且用尽本角色允许工具后仍缺失的核心事实，不要越界报告其他角色负责的指标；"
            "当结构化工具或 web_search 已补齐关键指标时，不要把“内部知识库返回 0 条”写成主要缺口（gaps 最多 3 条）；\n"
            "5. 取证完成后只输出 JSON："
            '{"summary":"结构化深度结论（充分展开关键数字、多期对比、逻辑推演与 [uid] 引用）","citations":["chunk_uid"],"gaps":["最多3条核心缺失项"]}，'
            "不要 Markdown 代码块，不要额外解释。"
        )

    def _worker_user(
        self,
        role: AgentRole,
        task: dict[str, Any],
        question: str,
        baseline_items: list[EvidenceItem] | None = None,
    ) -> str:
        parts = [
            f"标的：{task.get('stockName')}（{task.get('market')} {task.get('secid')}）",
            f"研究问题：{question}",
            f"你的关注点：{role.focus}",
            f"建议简短检索词：{role.query_hint}（web_search 建议“股票名+代码+2个关键词”）",
            f"预算：最多 {self._max_rounds} 轮、{self._max_tool_calls} 次工具调用。",
        ]
        baseline_text = _format_baseline_evidence(baseline_items or [])
        if baseline_text:
            parts.append(
                "已预取的团队公共基线证据（可直接用 [chunk_uid] 引用，无需重复调用已预取工具，请把预算留给本角色专属查询）：\n"
                + baseline_text
            )
        parts.append("请先调用本角色专属高信噪比工具补齐证据，然后只输出约定的 JSON。")
        return "\n".join(parts)

    @staticmethod
    def _moderator_system() -> str:
        return (
            "你是资深买方多 Agent 投研团队的仲裁 Agent（主笔）。你必须基于提供的 Worker findings 和 evidence 原文摘录，"
            "撰写一份结构清晰、数据扎实、可直接支撑投资研究决策的中文 Markdown 深度研报。\n"
            "硬性要求：\n"
            "1. 每个关键事实/数字必须使用精确的 [chunk_uid] 引用，且**每个引用必须单独放在方括号里**（例如 [uid1] [uid2]），"
            "严禁写成 [uid1, uid2] 或 【uid1】，严禁编造不存在的引用 ID、数字或日期；\n"
            "2. 严格区分 A 股与 H 股口径，同一指标不同报告期并列展示并明确标注期间；\n"
            "3. 正文 85% 以上篇幅必须提供有营养的分析（多期趋势与单季拐点、盈利质量、估值 vs 5年历史分位与 PB-ROE 匹配度、公告与经营层面风险因子），"
            "严禁在正文中大段重复“数据不足/无法判断/未取得××”，所有证据边界统一精炼收口在最后一节；\n"
            "4. 固定输出以下 5 个二级标题（不要增删改标题名；优先保证分析深度、数据完整度、定量推演与逻辑严密性，不人为压缩篇幅，确保每个章节都充分展开并完整收口）：\n"
            "   ## 核心结论与投资画像\n"
            "   ## 财务表现与盈利质量\n"
            "   ## 估值定位与安全边际\n"
            "   ## 风险因子与反向证据\n"
            "   ## 关键待跟踪指标与证据边界\n"
            "5. 严禁给出具体买入价、卖出价或目标价。\n"
            "6. 在写完第 5 个二级标题后，必须在全文最末尾另起一行输出全局剩余缺口标签："
            '<team_gaps>["最多3条团队全部证据汇总后仍未核实的核心业务研究缺口"]</team_gaps>；'
            "若各维度已充分闭环则输出 <team_gaps>[]</team_gaps>。"
            "已被任一角色或公共基线（含三表明细、主营构成）补齐的指标严禁再写入；"
            "禁止在 <team_gaps> 中出现 rag_search、chunk_uid、financial_snapshot、financial_details、"
            "segment_breakdown、web_search、fetch_url 或“内部知识库返回0条”等工程术语；"
            "若某项属季报制度性不强制披露（如三季报分部毛利率）且已有中报/年报构成，不得作为采集缺口报错。"
        )

    @staticmethod
    def _moderator_user(question: str, findings: list[dict[str, Any]],
                        conflicts: list[dict[str, Any]],
                        ledger: EvidenceLedger | None = None) -> str:
        evidence: list[dict[str, Any]] = []
        if ledger is not None:
            seen_uids: set[str] = set()
            for finding in findings:
                for uid in finding.get("citations") or []:
                    if uid in seen_uids:
                        continue
                    item = ledger.get(uid)
                    if item is None:
                        continue
                    seen_uids.add(uid)
                    max_excerpt = (4800 if item.source_type in ("FUNDAMENTALS", "FINANCIAL_DETAILS")
                                   else 3200 if item.source_type == "SEGMENT_BREAKDOWN"
                                   else 1800 if item.source_type == "DIVIDEND"
                                   else 1600 if item.source_type in ("QUOTE", "VALUATION_HISTORY")
                                   else 1000)
                    evidence.append({
                        "chunk_uid": item.chunk_uid,
                        "source_type": item.source_type,
                        "title": getattr(item, "title", "") or "",
                        "as_of": item.as_of,
                        "excerpt": " ".join(str(item.content or "").split())[:max_excerpt],
                    })
        payload: dict[str, Any] = {
            "question": question,
            "findings": [{
                "role": finding["title"], "summary": finding["summary"],
                "citations": finding["citations"], "gaps": finding["gaps"],
            } for finding in findings],
            "evidence": evidence,
            "conflicts": conflicts,
        }
        return json.dumps(payload, ensure_ascii=False, indent=2) + "\n请合成最终深度投研报告。"

    @staticmethod
    def _parse_arguments(raw: Any) -> dict[str, Any]:
        if isinstance(raw, dict):
            return raw
        try:
            parsed = json.loads(str(raw or "{}"))
        except json.JSONDecodeError as exc:
            raise ValueError("arguments must be valid json") from exc
        if not isinstance(parsed, dict):
            raise ValueError("arguments must be a json object")
        return parsed

    @staticmethod
    def _parse_finding(content: str, allowed_uids: set[str]) -> tuple[str, list[str], list[str]]:
        text = (content or "").strip()
        if text.startswith("```"):
            text = re.sub(r"^```[a-zA-Z]*\s*|\s*```$", "", text).strip()
        payload: Any = None
        try:
            payload = json.loads(text)
        except json.JSONDecodeError:
            match = re.search(r"\{.*\}", text, re.DOTALL)
            if match:
                try:
                    payload = json.loads(match.group(0))
                except json.JSONDecodeError:
                    payload = None
        if not isinstance(payload, dict):
            return "", [], []
        summary = str(payload.get("summary") or "").strip()
        raw_citations = payload.get("citations") or []
        citations = [str(uid) for uid in raw_citations if str(uid) in allowed_uids]
        gaps = [str(item) for item in (payload.get("gaps") or []) if str(item).strip()][:4]
        return summary, citations, gaps

    @staticmethod
    def _fallback_summary(role: AgentRole, items: list[Any]) -> tuple[str, list[str]]:
        if not items:
            return "", []
        lines = []
        citations = []
        for item in items[:3]:
            snippet = " ".join(str(getattr(item, "content", "") or "").split())[:140]
            uid = getattr(item, "chunk_uid", "")
            if snippet and uid:
                lines.append(f"- {snippet} [{uid}]")
                citations.append(uid)
        summary = f"{role.title}仅取到以下证据，未形成模型结论：\n" + "\n".join(lines)
        return summary, citations

    @staticmethod
    def _tool_message(items: list[Any], detail: dict[str, Any]) -> str:
        max_items = 10 if any(getattr(item, "source_type", "") == "ANNOUNCEMENT" for item in items) else 6

        def _limit_for(source_type: str) -> int:
            if source_type in ("FUNDAMENTALS", "FINANCIAL_DETAILS"):
                return 4800
            if source_type == "SEGMENT_BREAKDOWN":
                return 3200
            if source_type == "DIVIDEND":
                return 1800
            if source_type in ("QUOTE", "VALUATION_HISTORY"):
                return 1600
            if source_type == "ANNOUNCEMENT":
                return 1000
            return 800

        payload: dict[str, Any] = {
            "hits": len(items),
            "items": [{
                "chunk_uid": item.chunk_uid,
                "source_type": item.source_type,
                "trust_level": item.trust_level,
                "as_of": item.as_of,
                "excerpt": " ".join(str(item.content or "").split())[:_limit_for(str(item.source_type or ""))],
            } for item in items[:max_items]],
        }
        if detail.get("error"):
            payload["error"] = str(detail["error"])[:140]
        if detail.get("skipped"):
            payload["skipped"] = str(detail["skipped"])[:140]
        return json.dumps(payload, ensure_ascii=False)

    @staticmethod
    def _deterministic_report(task: dict[str, Any], question: str,
                              findings: list[dict[str, Any]],
                              conflicts: list[dict[str, Any]]) -> str:
        lines = [
            f"# {task.get('stockName')}（{task.get('market')} {task.get('secid')}）多 Agent 团队研报",
            "",
            f"**研究问题**：{question}",
            "",
            "> 说明：3 个 Worker Agent 独立取证，仲裁 Agent 只使用有引用的 finding 合成；"
            "某个 Agent 没有可引用证据时，其结论不进入最终报告。",
            "",
        ]
        for finding in findings:
            lines.append(f"## {finding['title']}")
            if finding.get("summary"):
                lines.append(finding["summary"])
            if finding.get("citations"):
                lines.append("- 引用：" + " ".join(f"[{uid}]" for uid in finding["citations"]))
            if finding.get("gaps"):
                lines.append("- 缺口：" + "；".join(finding["gaps"]))
            if not finding.get("citations"):
                lines.append("- 证据不足：该 Agent 没有产出可引用结论，不参与仲裁。")
            lines.append("")
        if conflicts:
            lines.append("## 跨报告期冲突")
            for conflict in conflicts:
                values = " / ".join(
                    f"{value.get('value')}@{value.get('asOf') or '未标注'}"
                    for value in conflict.get("values") or [])
                lines.append(f"- {conflict['metric']}：{values}（引用时必须绑定报告期）")
            lines.append("")
        supported = [finding["title"] for finding in findings if finding.get("citations")]
        lines.extend([
            "## 仲裁结论",
            f"- 有证据支撑的 Agent：{'、'.join(supported) if supported else '无'}",
            "- 结论只覆盖上述有引用支撑的部分；没有证据的视角不以常识补齐。",
        ])
        return "\n".join(lines)

    @staticmethod
    def _evidence_appendix(supported: list[dict[str, Any]], ledger: EvidenceLedger) -> str:
        uids: list[str] = []
        for finding in supported:
            for uid in finding.get("citations") or []:
                if uid not in uids:
                    uids.append(uid)
        lines = ["## 证据与引用"]
        if not uids:
            lines.append("- 本次没有可引用的证据块")
            return "\n".join(lines)
        lines.append(f"- 本次共引用 {len(uids)} 条证据块（阅读页「来源」段可逐条点开）：")
        source_labels = {
            "FUNDAMENTALS": "财报数据",
            "FINANCIAL_DETAILS": "三表明细",
            "SEGMENT_BREAKDOWN": "主营构成",
            "EXTERNAL_WEB": "联网资料",
            "RAG": "内部资料",
            "QUOTE": "实时行情",
            "VALUATION_HISTORY": "历史估值",
            "DIVIDEND": "分红记录",
            "FX": "参考汇率",
            "ANNOUNCEMENT": "公告",
        }
        for uid in uids:
            item = ledger.get(uid)
            if item is None:
                continue
            label = source_labels.get(str(item.source_type or "").upper(), "资料")
            lines.append(f"- [{uid}]（{label}，{item.as_of or '日期未标注'}）")
        return "\n".join(lines)

    def _deadline_ms(self, task: dict[str, Any]) -> int:
        overall = self._clock() + int(self._overall_timeout * 1000)
        raw = task.get("deadlineEpochMs")
        try:
            remaining = int(raw) if raw is not None else overall
        except (TypeError, ValueError):
            remaining = overall
        return max(self._clock() + 1000, min(overall, remaining))


def _format_baseline_evidence(items: list[EvidenceItem]) -> str:
    """Compact bounded summary of Phase 0 prefetched evidence injected into worker user prompts."""
    if not items:
        return ""
    lines: list[str] = []
    ann_count = 0
    for item in items:
        source_type = str(item.source_type or "").upper()
        if source_type == "ANNOUNCEMENT":
            if ann_count >= 8:
                continue
            ann_count += 1
            limit = 160
        elif source_type in ("FUNDAMENTALS", "FINANCIAL_DETAILS"):
            limit = 4800
        elif source_type == "SEGMENT_BREAKDOWN":
            limit = 3200
        elif source_type == "QUOTE":
            limit = 1600
        else:
            limit = 1000
        excerpt = " ".join(str(item.content or "").split())[:limit]
        lines.append(f"- [{item.chunk_uid}]（{source_type}，{item.as_of or '日期未标注'}）{excerpt}")
    return "\n".join(lines)


_TEAM_GAPS_BLOCK_RE = re.compile(r"<team_gaps>\s*(.*?)\s*</team_gaps>", re.IGNORECASE | re.DOTALL)
_TEAM_GAPS_OPEN_RE = re.compile(r"<team_gaps>.*$", re.IGNORECASE | re.DOTALL)
_INTERNAL_UID_TAG_RE = re.compile(
    r"\[(?:(?:fund|findet|seg|web|quote|valhist|ann|div|rag|fetched|fx|doc|task):[^\]\s]+|chunk_uid[:=][^\]\s]+)\]",
    re.IGNORECASE,
)
_INTERNAL_GAP_PHRASES_RE = re.compile(
    r"(?:内部知识库|内部文档库|内部文档|本地知识库)"
    r"[^；。]{0,40}?(?:返回\s*0\s*条|0\s*条|返回\s*0|为空|无可用)"
    r"(?:[，,、\s]*未能取得[^；。，,]{0,30}?切片)?"
    r"[，,；;：:\s]*",
    re.IGNORECASE,
)
_INTERNAL_TOOL_NAMES_RE = re.compile(
    r"[（(]?\b(?:rag_search|financial_snapshot|financial_details|segment_breakdown|"
    r"quote_snapshot|valuation_history|dividend_history|web_search|fetch_url|chunk_uid)\b[）)]?",
    re.IGNORECASE,
)


def _extract_moderator_gaps(text: str) -> tuple[str, list[str] | None]:
    """Strip ``<team_gaps>...</team_gaps>`` from moderator output and parse its JSON array."""
    raw = str(text or "")
    match = _TEAM_GAPS_BLOCK_RE.search(raw)
    if match is None:
        if _TEAM_GAPS_OPEN_RE.search(raw):
            return _TEAM_GAPS_OPEN_RE.sub("", raw).rstrip(), None
        return raw, None
    cleaned = (_TEAM_GAPS_BLOCK_RE.sub("", raw)).rstrip()
    body = match.group(1).strip()
    if body.startswith("```"):
        body = re.sub(r"^```[a-zA-Z]*\s*|\s*```$", "", body).strip()
    try:
        parsed = json.loads(body)
    except json.JSONDecodeError:
        return cleaned, None
    if not isinstance(parsed, list):
        return cleaned, None
    return cleaned, [str(entry) for entry in parsed if str(entry or "").strip()]


def _sanitize_team_gaps(gaps: list[str], *, max_items: int = 3) -> list[str]:
    """Remove internal tool names, UID tags and boilerplate empty-RAG complaints."""
    cleaned_list: list[str] = []
    seen: set[str] = set()
    for raw in gaps or []:
        text = " ".join(str(raw or "").split())
        if not text:
            continue
        text = _INTERNAL_UID_TAG_RE.sub("", text)
        text = _INTERNAL_GAP_PHRASES_RE.sub("", text)
        text = _INTERNAL_TOOL_NAMES_RE.sub("", text)
        text = re.sub(r"^[，,；;：:、\s]+|[，,；;：:、\s]+$", "", text)
        text = re.sub(r"[ \t]{2,}", " ", text).strip()
        if len(text) < 6 or text in seen:
            continue
        seen.add(text)
        cleaned_list.append(text)
        if len(cleaned_list) >= max_items:
            break
    return cleaned_list


def _remaining_team_gaps(findings: list[dict[str, Any]], ledger: EvidenceLedger) -> list[str]:
    """Deduplicate worker gaps and drop items already satisfied by another role's evidence."""
    sources = ledger.source_counts()
    has_valhist = sources.get("VALUATION_HISTORY", 0) > 0
    has_dividend = sources.get("DIVIDEND", 0) > 0
    has_fundamentals = sources.get("FUNDAMENTALS", 0) > 0
    has_financial_details = sources.get("FINANCIAL_DETAILS", 0) > 0
    has_segment_breakdown = sources.get("SEGMENT_BREAKDOWN", 0) > 0
    has_quote_yield = any(
        item.source_type == "QUOTE" and "股息率=" in str(item.content or "")
        for item in ledger.items.values()
    )

    candidates: list[str] = []
    seen: set[str] = set()
    for finding in findings:
        role = str(finding.get("role") or "")
        for raw in finding.get("gaps") or []:
            text = " ".join(str(raw or "").split())
            if not text or text in seen:
                continue
            # Filter out cross-role noise already covered by the shared ledger
            is_rag_only = (
                ("内部知识库" in text or "内部文档" in text or "rag_search" in text.lower())
                and ("0条" in text.replace(" ", "") or "返回0" in text.replace(" ", "") or "无可用" in text)
                and not any(k in text for k in ("偿付能力", "减值", "诉讼", "问询", "处罚", "同业", "分业务", "归因"))
            )
            if is_rag_only:
                continue
            mentions_peer_or_unannounced = any(
                k in text for k in ("同业", "横向", "未公告", "尚未公告", "可持续性", "2026年全年分红", "2027")
            )
            if (has_valhist or has_quote_yield) and role in ("financial", "risk") and not mentions_peer_or_unannounced:
                if any(k in text for k in ("PE/PB", "5年历史", "历史双分位", "股息率")):
                    continue
            if has_dividend and role in ("financial", "risk") and not mentions_peer_or_unannounced:
                if any(k in text for k in ("分红方案", "分红率", "历年分红")):
                    continue
            if has_fundamentals and role == "risk":
                if ("扣非净利" in text or "经营现金流" in text) and not any(
                    k in text for k in ("偿付能力", "不良率", "拨备", "房地产", "减值", "监管", "处罚", "问询", "诉讼")
                ):
                    continue
            if has_financial_details and not any(
                k in text for k in ("附注", "构成明细", "跌价", "账龄", "减值构成", "转嫁")
            ):
                if any(k in text for k in ("应收账款", "存货", "合同负债", "有息负债", "自由现金流", "资本开支", "营运资金")):
                    continue
            if has_segment_breakdown and not any(
                k in text for k in ("三季报", "一季报", "单季")
            ):
                if any(k in text for k in ("分产品", "分地区", "主营构成")):
                    continue
            seen.add(text)
            candidates.append(text)
    return _sanitize_team_gaps(candidates, max_items=4)


def _friendly_citation_title(item: Any) -> str | None:
    raw = str(getattr(item, "title", "") or "").strip()
    if raw and raw not in ("RAG 片段", "内部资料"):
        return raw
    as_of = str(getattr(item, "as_of", "") or "").strip() or "日期未标注"
    source_type = str(getattr(item, "source_type", "") or "").upper()
    if source_type == "FUNDAMENTALS":
        return f"财报快照（{as_of}）"
    if source_type == "FINANCIAL_DETAILS":
        return f"三表明细（{as_of}）"
    if source_type == "SEGMENT_BREAKDOWN":
        return f"主营构成（{as_of}）"
    if source_type == "QUOTE":
        return "实时行情快照"
    return f"资料库文档（{as_of}）"


def _financial_conflicts(ledger: EvidenceLedger) -> list[dict[str, Any]]:
    """Run period-conflict detection only on items with real reporting periods."""
    candidates = [{
        "chunk_uid": item.chunk_uid,
        "content": item.content,
        "as_of": item.as_of,
    } for item in ledger.ordered() if item.source_type in ("FUNDAMENTALS", "RAG")]
    return detect_conflicts(candidates)


def _trim_dangling_citation(text: str) -> str:
    """Strip an incomplete trailing '[uid' fragment if output hit a token ceiling mid-tag."""
    if not text:
        return text
    return re.sub(r"\[[A-Za-z0-9_.:\-]*$", "", text).rstrip()


_UID_LIKE_RE = re.compile(
    r"^(?:(?:[a-z_]+:[A-Za-z0-9_.:\-]+)|(?:c-[A-Za-z0-9_.:\-]+)|(?:demo-[A-Za-z0-9_.:\-]+)|(?:[a-f0-9]{12,}(?:-p\d+-[ct]\d+)?)|(?:\S+-p\d+-[ct]\d+))$"
)
_FULLWIDTH_UID_RE = re.compile(r"【\s*([A-Za-z0-9_.:\-]+)\s*】")
_MULTI_UID_BRACKET_RE = re.compile(r"\[([^\[\]]+[,;，；][^\[\]]+)\]")
_SINGLE_BRACKET_RE = re.compile(r"\[([A-Za-z0-9_.:\-]+)\]")


def _normalize_and_audit_citations(text: str, ledger_uids: set[str]) -> tuple[str, int, int]:
    """Normalize minor citation formatting quirks and strip fabricated UID tags.

    Normal domain brackets such as ``[601318]``, ``[2318.HK]``, ``[PE]`` or ``[1]`` are
    left untouched and never counted as invalid evidence citations.
    """
    normalized = _FULLWIDTH_UID_RE.sub(
        lambda m: f"[{m.group(1)}]" if m.group(1) in ledger_uids else m.group(0),
        text,
    )

    def _split_multi(match: re.Match[str]) -> str:
        parts = [p.strip() for p in re.split(r"[,;，；]+", match.group(1)) if p.strip()]
        if parts and all(part in ledger_uids for part in parts):
            return " ".join(f"[{part}]" for part in parts)
        return match.group(0)

    normalized = _MULTI_UID_BRACKET_RE.sub(_split_multi, normalized)

    valid_tokens: set[str] = set()
    invalid_tokens: set[str] = set()
    for match in _SINGLE_BRACKET_RE.finditer(normalized):
        token = match.group(1)
        if token in ledger_uids:
            valid_tokens.add(token)
        elif _UID_LIKE_RE.match(token):
            invalid_tokens.add(token)

    if valid_tokens and invalid_tokens:
        normalized = _SINGLE_BRACKET_RE.sub(
            lambda m: "" if m.group(1) in invalid_tokens else m.group(0),
            normalized,
        )
        # Clean up any double spaces left after stripping fake tags
        normalized = re.sub(r"[ \t]{2,}", " ", normalized)

    return normalized.strip(), len(valid_tokens), len(invalid_tokens)
