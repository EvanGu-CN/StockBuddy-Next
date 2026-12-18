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

from evidence.bundle import EvidenceItem
from rag.freshness import detect_conflicts

TOOL_TIMEOUT_SECONDS = 8.0
MAX_EXCERPT_CHARS = 320


@dataclass(frozen=True)
class AgentRole:
    key: str
    title: str
    focus: str
    query_hint: str
    tools: tuple[str, ...]


ROLES: tuple[AgentRole, ...] = (
    AgentRole(
        key="financial",
        title="财务 Agent",
        focus="只关注已披露财务事实：营业收入、利润、ROE、现金流、分红与报告期。",
        query_hint="营业收入 净利润 ROE 经营现金流 分红 报告期",
        tools=("financial_snapshot", "rag_search"),
    ),
    AgentRole(
        key="risk",
        title="风险 Agent",
        focus="只关注风险与反向证据：诉讼、减值、处罚、商誉、关联交易、审计意见与监管问询。",
        query_hint="诉讼 减值 处罚 商誉 关联交易 审计 监管问询 风险",
        tools=("rag_search", "web_search"),
    ),
    AgentRole(
        key="valuation",
        title="估值 Agent",
        focus="只关注估值线索：PE/PB、股息率、市值、可比公司与行业估值；禁止给出买卖价或目标价。",
        query_hint="PE PB 股息率 市值 可比公司 行业估值 估值分位",
        tools=("rag_search", "web_search"),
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


class MultiAgentResearchRunner:
    def __init__(self, llm: Any, toolbox: Any, *,
                 max_rounds: int = 2,
                 max_tool_calls_per_worker: int = 2,
                 max_tokens_per_round: int = 900,
                 token_budget_per_worker: int = 3000,
                 overall_timeout_seconds: float = 45.0,
                 clock: Callable[[], int] | None = None) -> None:
        self._llm = llm
        self._toolbox = toolbox
        self._max_rounds = max(1, int(max_rounds))
        self._max_tool_calls = max(1, int(max_tool_calls_per_worker))
        self._max_tokens_per_round = max(200, int(max_tokens_per_round))
        self._token_budget_per_worker = max(800, int(token_budget_per_worker))
        self._overall_timeout = max(5.0, float(overall_timeout_seconds))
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

        results = await asyncio.gather(*[
            self._run_worker(role, task, question, ledger, deadline, cancelled)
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

        conflicts = detect_conflicts([{
            "chunk_uid": item.chunk_uid,
            "content": item.content,
            "as_of": item.as_of,
        } for item in ledger.ordered()])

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

        citations = [{"chunk_uid": item.chunk_uid, "page_no": None,
                      "section_path": getattr(item, "title", None)} for item in unique_used]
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

        trace = {
            "mode": "MULTI_AGENT",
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
            },
            "budget": {
                "maxWorkers": len(ROLES),
                "maxRounds": self._max_rounds,
                "maxToolCallsPerWorker": self._max_tool_calls,
                "tokenBudgetPerWorker": self._token_budget_per_worker,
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

    async def _run_worker(self, role: AgentRole, task: dict[str, Any], question: str,
                          ledger: EvidenceLedger, deadline: int,
                          cancel_check: Callable[[], Awaitable[bool]]) -> dict[str, Any]:
        started = time.perf_counter()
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
            {"role": "user", "content": self._worker_user(role, task, question)},
        ]
        collected: list[Any] = []
        last_content = ""

        for round_no in range(1, self._max_rounds + 1):
            if await cancel_check():
                trace.update(status="CANCELLED")
                break
            if self._clock() >= deadline:
                trace.update(status="DEGRADED", stopReason="deadline")
                break
            if trace["promptTokens"] + trace["completionTokens"] >= self._token_budget_per_worker:
                trace.update(status="DEGRADED", stopReason="token_budget")
                break
            try:
                response = await self._llm.chat(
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
                tool_started = time.perf_counter()
                try:
                    items, detail = await asyncio.wait_for(
                        self._toolbox.dispatch(name, task, arguments), timeout=TOOL_TIMEOUT_SECONDS)
                    step["elapsedMs"] = int((time.perf_counter() - tool_started) * 1000)
                    step["items"] = len(items)
                    if detail.get("error"):
                        step.update(status="ERROR", error=str(detail["error"])[:120])
                    elif detail.get("skipped"):
                        step.update(status="SKIPPED", error=str(detail["skipped"])[:120])
                    ledger.add(items)
                    collected.extend(items)
                    messages.append({"role": "tool", "tool_call_id": call_id,
                                     "content": self._tool_message(items, detail)})
                except asyncio.TimeoutError:
                    step.update(status="TIMEOUT", elapsedMs=int((time.perf_counter() - tool_started) * 1000),
                                error=f"timeout>{TOOL_TIMEOUT_SECONDS:g}s")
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

        allowed_uids = {item.chunk_uid for item in collected}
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
                response = await self._llm.chat(
                    synthesis, tools=None, temperature=0.1, thinking=False,
                    disable_thinking=True, deadline_epoch_ms=deadline, max_tokens=700,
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
        trace.update(summary=summary[:600], citations=citations[:6],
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
        conflicts = detect_conflicts([{
            "chunk_uid": item.chunk_uid, "content": item.content, "as_of": item.as_of,
        } for item in ledger.ordered()])

        if not supported:
            trace.update(status="DEGRADED", summary="没有 Worker 产出可引用结论")
            trace["elapsedMs"] = int((time.perf_counter() - started) * 1000)
            return {"report": self._deterministic_report(task, question, findings, conflicts),
                    "trace": trace, "invalidCitations": 0, "promptTokens": 0,
                    "completionTokens": 0, "model": ""}

        if await cancel_check():
            trace.update(status="CANCELLED")
            return {"report": self._deterministic_report(task, question, findings, conflicts),
                    "trace": trace, "invalidCitations": 0, "promptTokens": 0,
                    "completionTokens": 0, "model": ""}

        ledger_uids = set(ledger.items)
        messages = [
            {"role": "system", "content": self._moderator_system()},
            {"role": "user", "content": self._moderator_user(question, supported, conflicts)},
        ]
        text = ""
        try:
            response = await self._llm.chat(
                messages, temperature=0.1, thinking=False, disable_thinking=True,
                deadline_epoch_ms=deadline, max_tokens=2400,
            )
            trace["promptTokens"] = int(getattr(response, "prompt_tokens", 0) or 0)
            trace["completionTokens"] = int(getattr(response, "completion_tokens", 0) or 0)
            trace["model"] = str(getattr(response, "model", "") or "")
            text = _trim_dangling_citation(str(getattr(response, "content", "") or "").strip())
        except Exception as exc:  # noqa: BLE001 - moderator failure falls back to deterministic
            trace.update(status="DEGRADED", gaps=[f"仲裁 LLM 失败：{type(exc).__name__}"])

        invalid = 0
        if text:
            cited = set(re.findall(r"\[([A-Za-z0-9_.:\-]+)\]", text))
            invalid = len(cited - ledger_uids)
        if not text or invalid > 0 or not re.search(r"\[[A-Za-z0-9_.:\-]+\]", text):
            if text and trace["status"] == "OK":
                trace.update(status="DEGRADED", gaps=["仲裁输出引用了不存在的证据，已回退到确定性合成"])
            text = self._deterministic_report(task, question, findings, conflicts)
            trace["fallback"] = True

        trace.update(summary=text[:400],
                     citations=[uid for finding in supported for uid in finding["citations"]][:8])
        trace["elapsedMs"] = int((time.perf_counter() - started) * 1000)
        return {"report": text, "trace": trace, "invalidCitations": invalid,
                "promptTokens": trace["promptTokens"],
                "completionTokens": trace["completionTokens"], "model": trace["model"]}

    # ------------------------------------------------------------------
    # prompt / parsing / report helpers
    # ------------------------------------------------------------------

    def _worker_system(self, role: AgentRole) -> str:
        return (
            f"你是「{role.title}」，只负责一个研究视角：{role.focus}\n"
            f"你只能调用这些工具：{', '.join(role.tools)}；调用其他工具会被服务端拒绝。\n"
            "硬性规则：\n"
            "1. 只引用工具返回的 chunk_uid，格式 [uid]；不得编造数字、日期、来源或公司事实；\n"
            "2. 证据不足时在 gaps 里明确写缺什么，不推测、不补常识；\n"
            "3. 禁止给出买入价、卖出价或目标价；\n"
            "4. 取证完成后只输出 JSON："
            '{"summary":"你的视角结论","citations":["chunk_uid"],"gaps":["缺失项"]}，'
            "不要 Markdown 代码块，不要额外解释。"
        )

    def _worker_user(self, role: AgentRole, task: dict[str, Any], question: str) -> str:
        return (
            f"标的：{task.get('stockName')}（{task.get('market')} {task.get('secid')}）\n"
            f"研究问题：{question}\n"
            f"你的关注点：{role.focus}\n"
            f"建议检索词：{role.query_hint}\n"
            f"预算：最多 {self._max_rounds} 轮、{self._max_tool_calls} 次工具调用。\n"
            "请先调用工具取证，然后只输出约定的 JSON。"
        )

    @staticmethod
    def _moderator_system() -> str:
        return (
            "你是多 Agent 投研团队的仲裁 Agent。你只能使用给定的 Worker findings 与证据引用，"
            "不得新增事实、不得补写没有引用的结论。\n"
            "要求：\n"
            "1. 每条要点只保留 1~2 个最关键的 [chunk_uid] 引用，避免同一句末尾重复堆叠多个相同来源标签；\n"
            "2. 同一指标在不同报告期取值不同时必须并列报告期与数值，不得合并；\n"
            "3. 没有证据的视角不要写；每个维度控制在 3~4 条精炼要点；\n"
            "4. 输出中文 Markdown，结构固定为：## 财务事实 / ## 风险与反证 / ## 估值线索 / ## 仲裁结论；\n"
            "5. 必须在末尾输出 ## 仲裁结论（100~150 字，综合已支撑视角并点明最关键证据缺口）；\n"
            "6. 禁止给出买入价、卖出价或目标价。"
        )

    @staticmethod
    def _moderator_user(question: str, findings: list[dict[str, Any]],
                        conflicts: list[dict[str, Any]]) -> str:
        payload = {
            "question": question,
            "findings": [{
                "role": finding["title"], "summary": finding["summary"],
                "citations": finding["citations"], "gaps": finding["gaps"],
            } for finding in findings],
            "conflicts": conflicts,
        }
        return json.dumps(payload, ensure_ascii=False, indent=2) + "\n请合成最终研报。"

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
        payload: dict[str, Any] = {
            "hits": len(items),
            "items": [{
                "chunk_uid": item.chunk_uid,
                "source_type": item.source_type,
                "trust_level": item.trust_level,
                "as_of": item.as_of,
                "excerpt": " ".join(str(item.content or "").split())[:MAX_EXCERPT_CHARS],
            } for item in items[:5]],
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
        for uid in uids:
            item = ledger.get(uid)
            if item is None:
                continue
            lines.append(f"- [{uid}]（{item.source_type}，{item.as_of or '日期未标注'}）")
        return "\n".join(lines)

    def _deadline_ms(self, task: dict[str, Any]) -> int:
        overall = self._clock() + int(self._overall_timeout * 1000)
        raw = task.get("deadlineEpochMs")
        try:
            remaining = int(raw) if raw is not None else overall
        except (TypeError, ValueError):
            remaining = overall
        return max(self._clock() + 1000, min(overall, remaining))


def _trim_dangling_citation(text: str) -> str:
    """Strip an incomplete trailing '[uid' fragment if output hit a token ceiling mid-tag."""
    if not text:
        return text
    return re.sub(r"\[[A-Za-z0-9_.:\-]*$", "", text).rstrip()
