"""O-01 有界 tool loop：模型自主调用证据工具，但预算、超时、白名单与审计全部在服务端。

设计取舍：

* 静态 ``EvidencePipeline`` 是「四路并行预取」，模型只是读者；tool loop 让模型决定
  「下一步查什么」，但每一层都有硬边界：最多 ``max_rounds`` 轮、``max_tool_calls``
  次调用、``token_budget`` 个 token、单工具超时与整包 deadline。
* 模型只能选择工具与参数，``(market, secid)`` 与 URL 白名单由服务端绑定；
  任何越界（未知工具、非法参数、非白名单域名）都记为 trace 的 BLOCKED/ERROR，
  不会中断估值任务，也不会被重试放大。
* 每一步都写入 ``report.toolTrace``，随证据报告一起落库（成功进 citations，
  拒答进 ai_task_items.evidence_report_json），因此可以按 trace 回放这次调用。
"""
from __future__ import annotations

import asyncio
import json
import time
from typing import Any

from evidence.bundle import EvidenceBundle
from evidence.pipeline import select_items
from evidence.tools import EvidenceToolbox, ToolBlockedError, ToolError

SYSTEM_PROMPT = """你是 A/H 股估值取证代理。你只能通过工具获取事实，不得编造数字、日期或来源。
规则：
1. 优先并行调用 financial_snapshot（最新多期财报事实）和 quote_snapshot（只读现价/PE/PB 快照）；
   A 股按需补充 valuation_history（近5年PE/PB分位）、dividend_history（现金分红与分红率）及 announcements（近期公告）；
   港股若财报披露币种与交易币种不一致，务必调用 fx_rate 获取 HKD/CNY 汇率；
   需要内部文档用 rag_search；需要公开财报/一致预期/行业格局用 web_search；只有要核对网页原文时才 fetch_url。
2. 工具参数只决定「查什么」；市场与证券代码由系统绑定，不要尝试改写。
3. 证据足够时停止调用工具，并输出一句「取证完成」。
4. 证据不足时明确说明缺什么，不要臆测。
5. 禁止输出任何买入/卖出价格档位。

预算：最多 {rounds} 轮、{calls} 次工具调用、约 {tokens} tokens。"""

TOOL_RESULT_EXCERPT_CHARS = 300
MAX_TOOL_RESULT_ITEMS = 5


def _count_by_source(items: list[Any]) -> dict[str, int]:
    counts: dict[str, int] = {}
    for item in items:
        counts[item.source_type] = counts.get(item.source_type, 0) + 1
    return counts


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


class EvidenceToolLoop:
    def __init__(self, toolbox: EvidenceToolbox, max_rounds: int = 3,
                 max_tool_calls: int = 8, token_budget: int = 16000,
                 max_tokens_per_round: int | None = 4096,
                 per_tool_timeout_seconds: float = 8.0,
                 overall_timeout_seconds: float = 25.0) -> None:
        self._toolbox = toolbox
        self._max_rounds = max(1, int(max_rounds))
        self._max_tool_calls = max(1, int(max_tool_calls))
        raw_budget = int(token_budget)
        self._token_budget = 0 if raw_budget <= 0 else max(500, raw_budget)
        self._max_tokens_per_round = (None if max_tokens_per_round is None or int(max_tokens_per_round) <= 0
                                      else max(120, int(max_tokens_per_round)))
        self._per_tool_timeout = max(1.0, float(per_tool_timeout_seconds))
        self._overall_timeout = max(2.0, float(overall_timeout_seconds))

    def _system_prompt(self) -> str:
        return SYSTEM_PROMPT.format(rounds=self._max_rounds, calls=self._max_tool_calls,
                                    tokens=self._token_budget)

    @staticmethod
    def _user_prompt(task: dict[str, Any]) -> str:
        mode = str(task.get("valuationMode") or "COMPREHENSIVE").upper()
        hint = ("快速模式：优先 1~2 次调用，覆盖最新财报与一条公开信息即可。"
                if mode == "QUICK" else
                "全面模式：覆盖财报事实、公告/新闻、行业或风险信息；不必凑满工具调用。")
        return (f"标的：{task.get('stockName') or task.get('secid')}"
                f"（{task.get('market')} {task.get('secid')}）\n"
                f"估值模式：{mode}\n任务：为随后的估值研究收集可核验证据。{hint}")

    async def gather(self, task: dict[str, Any], llm: Any) -> EvidenceBundle:
        started = time.perf_counter()
        deadline_ms = self._deadline_ms(task)
        messages: list[dict[str, Any]] = [
            {"role": "system", "content": self._system_prompt()},
            {"role": "user", "content": self._user_prompt(task)},
        ]
        collected: list[Any] = []
        errors: list[str] = []
        skipped: list[str] = []
        providers: dict[str, dict[str, Any]] = {}
        steps: list[dict[str, Any]] = []
        prompt_tokens = 0
        completion_tokens = 0
        rounds_used = 0
        tool_calls_used = 0
        degraded = False
        empty_rag_seen = False
        stopped = "max_rounds"

        for round_no in range(1, self._max_rounds + 1):
            if self._token_budget > 0 and prompt_tokens + completion_tokens >= self._token_budget:
                stopped = "token_budget"
                break
            if int(time.time() * 1000) >= deadline_ms:
                stopped = "deadline"
                break
            try:
                response = await llm.chat(
                    messages, tools=self._toolbox.specs(), tool_choice="auto",
                    temperature=0.2, thinking=False, disable_thinking=True,
                    deadline_epoch_ms=deadline_ms,
                    max_tokens=self._max_tokens_per_round,
                )
            except Exception as exc:  # noqa: BLE001 - bounded failure, never crash the task
                errors.append(f"llm:{type(exc).__name__}")
                degraded = True
                stopped = "llm_error"
                break

            rounds_used = round_no
            prompt_tokens += int(getattr(response, "prompt_tokens", 0) or 0)
            completion_tokens += int(getattr(response, "completion_tokens", 0) or 0)
            calls = [call for call in (getattr(response, "tool_calls", None) or [])
                     if isinstance(call, dict)]
            if not calls:
                stopped = "no_tool_call"
                break

            messages.append({
                "role": "assistant",
                "content": str(getattr(response, "content", "") or ""),
                "tool_calls": calls,
            })

            limit_reached = False
            for call in calls:
                if tool_calls_used >= self._max_tool_calls:
                    stopped = "tool_call_limit"
                    limit_reached = True
                    break
                tool_calls_used += 1
                function = call.get("function") or {}
                name = str(function.get("name") or "")
                call_id = str(call.get("id") or f"{name}-{tool_calls_used}")
                step: dict[str, Any] = {
                    "round": round_no, "tool": name or "(empty)", "status": "OK",
                    "items": 0, "elapsedMs": 0,
                }
                try:
                    args = _parse_arguments(function.get("arguments"))
                except ValueError as exc:
                    step.update(status="ERROR", error=f"bad_arguments:{exc}")
                    errors.append(f"{name or '(empty)'}:bad_arguments")
                    degraded = True
                    steps.append(step)
                    messages.append({"role": "tool", "tool_call_id": call_id,
                                     "content": json.dumps({"error": "invalid arguments"},
                                                           ensure_ascii=False)})
                    continue
                if args.get("query"):
                    step["query"] = str(args["query"])[:120]

                if name == "rag_search" and empty_rag_seen:
                    step.update(status="SKIPPED", error="rag_empty_for_entity")
                    skipped.append("rag_search:rag_empty_for_entity")
                    stats = providers.setdefault(name, {"calls": 0, "items": 0, "elapsedMs": 0})
                    stats["calls"] += 1
                    stats["skipped"] = "rag_empty_for_entity"
                    steps.append(step)
                    messages.append({"role": "tool", "tool_call_id": call_id,
                                     "content": json.dumps({
                                         "hits": 0,
                                         "skipped": "rag_empty_for_entity",
                                         "hint": "内部知识库暂无该标的文档，请勿再次调用 rag_search，直接基于已有证据或使用 web_search。",
                                     }, ensure_ascii=False)})
                    continue

                tool_started = time.perf_counter()
                try:
                    items, detail = await asyncio.wait_for(
                        self._toolbox.dispatch(name, task, args),
                        timeout=self._per_tool_timeout)
                    step["elapsedMs"] = int((time.perf_counter() - tool_started) * 1000)
                    step["items"] = len(items)
                    if detail.get("error"):
                        step["status"] = "ERROR"
                        step["error"] = str(detail["error"])[:140]
                    elif detail.get("skipped"):
                        step["status"] = "SKIPPED"
                        step["error"] = str(detail["skipped"])[:140]
                    elif detail.get("degraded"):
                        step["status"] = "DEGRADED"
                    collected.extend(items)
                    stats = providers.setdefault(name, {"calls": 0, "items": 0, "elapsedMs": 0})
                    stats["calls"] += 1
                    stats["items"] += len(items)
                    stats["elapsedMs"] += step["elapsedMs"]
                    if step["status"] == "ERROR":
                        stats["error"] = step["error"]
                        errors.append(f"{name}:{step['error']}")
                        degraded = True
                    elif step["status"] == "SKIPPED":
                        stats["skipped"] = step["error"]
                        skipped.append(f"{name}:{step['error']}")
                    elif step["status"] == "DEGRADED":
                        stats["degraded"] = True
                        degraded = True
                    if name == "rag_search" and len(items) == 0 and step["status"] == "OK":
                        empty_rag_seen = True
                    messages.append({"role": "tool", "tool_call_id": call_id,
                                     "content": self._tool_message(items, detail, tool_name=name)})
                except asyncio.TimeoutError:
                    step.update(status="TIMEOUT",
                                elapsedMs=int((time.perf_counter() - tool_started) * 1000),
                                error=f"timeout>{self._per_tool_timeout:g}s")
                    errors.append(f"{name}:timeout")
                    degraded = True
                    providers.setdefault(name, {"calls": 0, "items": 0, "elapsedMs": 0})
                    providers[name]["calls"] += 1
                    providers[name]["error"] = "timeout"
                    messages.append({"role": "tool", "tool_call_id": call_id,
                                     "content": json.dumps({"error": "tool timeout"},
                                                           ensure_ascii=False)})
                except ToolBlockedError as exc:
                    step.update(status="BLOCKED",
                                elapsedMs=int((time.perf_counter() - tool_started) * 1000),
                                error=str(exc)[:160])
                    skipped.append(f"{name}:blocked")
                    providers.setdefault(name, {"calls": 0, "items": 0, "elapsedMs": 0})
                    providers[name]["calls"] += 1
                    providers[name]["skipped"] = "blocked"
                    messages.append({"role": "tool", "tool_call_id": call_id,
                                     "content": json.dumps(
                                         {"error": "blocked by fetch whitelist"},
                                         ensure_ascii=False)})
                except ToolError as exc:
                    step.update(status="ERROR",
                                elapsedMs=int((time.perf_counter() - tool_started) * 1000),
                                error=str(exc)[:160])
                    errors.append(f"{name}:{str(exc)[:60]}")
                    degraded = True
                    providers.setdefault(name, {"calls": 0, "items": 0, "elapsedMs": 0})
                    providers[name]["calls"] += 1
                    providers[name]["error"] = str(exc)[:60]
                    messages.append({"role": "tool", "tool_call_id": call_id,
                                     "content": json.dumps({"error": str(exc)[:120]},
                                                           ensure_ascii=False)})
                except Exception as exc:  # noqa: BLE001 - one tool fault must not abort the loop
                    step.update(status="ERROR",
                                elapsedMs=int((time.perf_counter() - tool_started) * 1000),
                                error=type(exc).__name__)
                    errors.append(f"{name}:{type(exc).__name__}")
                    degraded = True
                    providers.setdefault(name, {"calls": 0, "items": 0, "elapsedMs": 0})
                    providers[name]["calls"] += 1
                    providers[name]["error"] = type(exc).__name__
                    messages.append({"role": "tool", "tool_call_id": call_id,
                                     "content": json.dumps({"error": type(exc).__name__},
                                                           ensure_ascii=False)})
                steps.append(step)
            if limit_reached:
                break

        selected = select_items(collected)
        trace = {
            "mode": "AGENT",
            "rounds": rounds_used,
            "roundsLimit": self._max_rounds,
            "toolCalls": tool_calls_used,
            "toolCallsLimit": self._max_tool_calls,
            "tokensUsed": prompt_tokens + completion_tokens,
            "tokenBudget": self._token_budget,
            "stoppedBy": stopped,
            "steps": steps,
        }
        report = {
            "total": len(selected),
            "candidates": len(collected),
            "counts": _count_by_source(collected),
            "returnedCounts": _count_by_source(selected),
            "errors": sorted(set(errors)),
            "skipped": sorted(set(skipped)),
            "degraded": degraded,
            "providers": providers,
            "elapsedMs": int((time.perf_counter() - started) * 1000),
            "toolTrace": trace,
            "tokens": {"promptTokens": prompt_tokens, "completionTokens": completion_tokens},
        }
        return EvidenceBundle(items=tuple(selected), report=report)

    def _deadline_ms(self, task: dict[str, Any]) -> int:
        overall = int(time.time() * 1000) + int(self._overall_timeout * 1000)
        raw = task.get("deadlineEpochMs")
        try:
            remaining = int(raw) if raw is not None else overall
        except (TypeError, ValueError):
            remaining = overall
        return max(int(time.time() * 1000) + 1000, min(overall, remaining))

    @staticmethod
    def _tool_message(items: list[Any], detail: dict[str, Any], *, tool_name: str = "") -> str:
        payload: dict[str, Any] = {
            "hits": len(items),
            "items": [{
                "chunk_uid": item.chunk_uid,
                "source_type": item.source_type,
                "trust_level": item.trust_level,
                "title": item.title,
                "as_of": item.as_of,
                "excerpt": " ".join(str(item.content or "").split())[:TOOL_RESULT_EXCERPT_CHARS],
            } for item in items[:MAX_TOOL_RESULT_ITEMS]],
        }
        if detail.get("error"):
            payload["error"] = str(detail["error"])[:140]
        if detail.get("skipped"):
            payload["skipped"] = str(detail["skipped"])[:140]
        if tool_name == "rag_search" and not items and not detail.get("error"):
            payload["hint"] = "内部知识库暂无该标的文档，请勿再次调用 rag_search，改用 web_search 或停止取证。"
        return json.dumps(payload, ensure_ascii=False)
