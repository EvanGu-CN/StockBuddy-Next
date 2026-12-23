"""Two-stage valuation runner: Stage 1 evidence research -> bounded Stage 2 JSON."""
from __future__ import annotations

import json
import re
import time
from decimal import ROUND_HALF_UP, Decimal
from typing import Any, Awaitable, Callable

from core.llm_client import LLMError, LLMResponse
from core.llm_provider import ByokProfileError, ResolvedLLM, make_task_resolver
from core.llm_router import bind_llm_route
from evidence.bundle import EvidenceBundle, normalize_bundle, summarize_report
from valuation.prompts import (COMPREHENSIVE, build_stage1_messages,
                              build_stage2_messages, normalize_mode)

_FORBIDDEN_KEY_FRAGMENTS = ("buy_price", "sell_price", "buy_level", "sell_level",
                            "buyprices", "sellprices", "buyprice", "sellprice")
_WRAPPED_UID_RE = re.compile(
    r"([ \t]*)\[(?:chunk_uid|chunkUid|uid)\s*[:=]\s*([A-Za-z0-9_.:-]+)\]",
    re.IGNORECASE,
)
_WRAPPER_PREFIX_RE = re.compile(r"^(?:chunk_uid|chunkUid|uid)\s*[:=]\s*", re.IGNORECASE)


def _build_uid_resolver(evidence: list[dict[str, Any]]) -> Callable[[str], str | None]:
    """Build exact + unique-suffix resolver against real evidence chunk_uids."""
    known: set[str] = set()
    suffix_counts: dict[str, int] = {}
    suffix_target: dict[str, str] = {}
    for raw in evidence or []:
        uid = str(raw.get("chunk_uid") or "").strip()
        if not uid or uid in known:
            continue
        known.add(uid)
        if ":" in uid:
            suffix = uid.split(":", 1)[1].lower()
            if len(suffix) >= 8:
                suffix_counts[suffix] = suffix_counts.get(suffix, 0) + 1
                suffix_target[suffix] = uid
    unique_suffix = {
        suffix: suffix_target[suffix]
        for suffix, count in suffix_counts.items()
        if count == 1
    }

    def resolve(raw_uid: str) -> str | None:
        cleaned = (raw_uid or "").strip()
        if not cleaned:
            return None
        if cleaned in known:
            return cleaned
        unwrapped = _WRAPPER_PREFIX_RE.sub("", cleaned).strip()
        if unwrapped in known:
            return unwrapped
        return unique_suffix.get(unwrapped.lower())

    return resolve


def normalize_stage1_citations(text: str, evidence: list[dict[str, Any]]) -> str:
    """Rewrite model-wrapped ``[chunk_uid:xxx]`` back to real ``[canonical_uid]``."""
    if not text:
        return text
    resolve = _build_uid_resolver(evidence)

    def _replace(match: re.Match[str]) -> str:
        leading_ws, inner = match.group(1), match.group(2)
        canonical = resolve(inner)
        if canonical:
            return f"{leading_ws}[{canonical}]"
        return ""

    return _WRAPPED_UID_RE.sub(_replace, text)


class Stage2Error(ValueError):
    """Raised when Stage 2 output is not a valid bounded valuation JSON."""


def enriched_citations(model_citations: Any, evidence: list[dict[str, Any]],
                       report: dict[str, Any] | None) -> dict[str, Any]:
    """合并模型引用与真实证据元数据，让前端能逐条溯源（来源 / 日期 / 链接 / chunk_uid）。

    模型只被要求返回 ``chunk_uid + note``；来源类型、可信度、标题、链接与日期一律由
    evidence bundle 提供，绝不信任模型自述的来源。
    """
    resolve_uid = _build_uid_resolver(evidence)
    notes: dict[str, str] = {}
    unmatched: list[dict[str, Any]] = []
    for entry in model_citations or []:
        if not isinstance(entry, dict):
            continue
        raw_uid = str(entry.get("chunk_uid") or "").strip()
        uid = resolve_uid(raw_uid) or _WRAPPER_PREFIX_RE.sub("", raw_uid).strip()
        note = str(entry.get("note") or "").strip()
        if uid:
            notes[uid] = note
        elif note:
            unmatched.append({"chunk_uid": "", "note": note, "cited": True})

    items: list[dict[str, Any]] = []
    known: set[str] = set()
    for raw in evidence or []:
        uid = str(raw.get("chunk_uid") or "").strip()
        if not uid:
            continue
        known.add(uid)
        items.append({
            "chunk_uid": uid,
            "source_type": raw.get("source_type") or "TASK",
            "trust_level": raw.get("trust_level"),
            "title": raw.get("title") or "",
            "url": raw.get("url"),
            "as_of": raw.get("as_of"),
            "snippet": str(raw.get("content") or "").strip()[:260] or None,
            "note": notes.get(uid, ""),
            "cited": uid in notes,
        })
    for uid, note in notes.items():
        if uid not in known:
            items.append({
                "chunk_uid": uid, "source_type": None, "trust_level": None,
                "title": "", "url": None, "as_of": None, "note": note, "cited": True,
            })
    items.extend(unmatched)
    return {"items": items, "report": report or {}}


def _check_forbidden(node: Any) -> None:
    if isinstance(node, dict):
        for key, value in node.items():
            lowered = str(key).lower()
            if any(fragment in lowered for fragment in _FORBIDDEN_KEY_FRAGMENTS):
                raise Stage2Error("must not output buy/sell price levels")
            _check_forbidden(value)
    elif isinstance(node, list):
        for item in node:
            _check_forbidden(item)


def parse_stage2_json(text: str) -> dict[str, Any]:
    content = (text or "").strip()
    if content.startswith("```"):
        content = content.strip("`")
        if content.startswith("json"):
            content = content[4:]
    start = content.find("{")
    end = content.rfind("}")
    if start < 0 or end <= start:
        raise Stage2Error("no json object found")
    try:
        data = json.loads(content[start:end + 1])
    except json.JSONDecodeError as exc:
        raise Stage2Error(f"invalid json: {exc.msg}") from exc
    if not isinstance(data, dict):
        raise Stage2Error("json root must be an object")
    scenarios = data.get("scenarios")
    if not isinstance(scenarios, list) or not scenarios:
        raise Stage2Error("scenarios missing")

    # 服务端自检：模型不可信，三情景（区间或点值）/概率/边界/下行压力测试必须在这里先过一遍，
    # 否则会把占位值、区间倒挂或错误加权值丢给 Java 的 ValuationContractValidator 再被拒。
    seen: dict[str, tuple[Decimal, Decimal, Decimal]] = {}
    probs: dict[str, Decimal] = {}
    any_band = False
    probability_sum = Decimal(0)
    weighted_sum = Decimal(0)
    for scenario in scenarios:
        if not isinstance(scenario, dict) or "name" not in scenario:
            raise Stage2Error("scenario requires name and value")
        name = str(scenario.get("name") or "").strip().lower()
        if name not in ("bear", "base", "bull"):
            raise Stage2Error(f"unknown scenario name: {name or '(empty)'}")
        if name in seen:
            raise Stage2Error(f"duplicate scenario: {name}")

        has_band_field = any(scenario.get(k) is not None for k in ("low", "mid", "high"))
        if has_band_field:
            any_band = True
            low = _positive_scenario_decimal(scenario.get("low"), f"scenario {name} low")
            mid = _positive_scenario_decimal(scenario.get("mid"), f"scenario {name} mid")
            high = _positive_scenario_decimal(scenario.get("high"), f"scenario {name} high")
            if not (low <= mid <= high):
                raise Stage2Error(f"scenario {name} must satisfy low <= mid <= high")
            if scenario.get("value") is not None:
                raw_value = _positive_scenario_decimal(scenario.get("value"), f"scenario {name} value")
                if abs(raw_value - mid) > Decimal("0.01"):
                    raise Stage2Error(f"scenario {name} value must match mid")
            scenario["value"] = float(mid)
        else:
            if "value" not in scenario:
                raise Stage2Error("scenario requires name and value")
            mid = _positive_scenario_decimal(scenario.get("value"), f"scenario {name} value")
            low = mid
            high = mid

        try:
            probability = Decimal(str(scenario.get("probability", 0)))
        except (TypeError, ValueError, ArithmeticError) as exc:
            raise Stage2Error(f"scenario {name} probability must be numeric") from exc
        if not probability.is_finite() or probability < 0:
            raise Stage2Error(f"scenario {name} probability must be non-negative")
        seen[name] = (low, mid, high)
        probs[name] = probability
        probability_sum += probability
        weighted_sum += (mid * probability / Decimal(100)).quantize(
            Decimal("0.000001"), rounding=ROUND_HALF_UP
        )

    for required in ("bear", "base", "bull"):
        if required not in seen:
            raise Stage2Error(f"scenario {required} is required")
    bear_low, bear_mid, bear_high = seen["bear"]
    _, base_mid, _ = seen["base"]
    bull_low, bull_mid, bull_high = seen["bull"]
    if bear_mid > base_mid or base_mid > bull_mid:
        raise Stage2Error("scenario ordering must satisfy bear <= base <= bull")
    if any_band:
        if bear_mid >= base_mid or base_mid >= bull_mid:
            raise Stage2Error("scenario mids must satisfy bear < base < bull")
        if bear_high > base_mid or base_mid > bull_low:
            raise Stage2Error("scenario bands must satisfy bear.high <= base.mid <= bull.low")
    if abs(probability_sum - Decimal(100)) > Decimal("0.01"):
        raise Stage2Error(f"scenario probabilities must sum to 100, got {probability_sum}")

    stress = data.get("downside_stress")
    if stress is not None:
        if not isinstance(stress, dict):
            raise Stage2Error("downside_stress must be an object")
        stress_value = _positive_scenario_decimal(stress.get("value"), "downside_stress value")
        if stress_value > bear_mid or stress_value >= base_mid:
            raise Stage2Error("downside_stress value must be <= bear.mid and < base.mid")
        if stress.get("thesis_survives") is not None and not isinstance(stress.get("thesis_survives"), bool):
            raise Stage2Error("downside_stress thesis_survives must be a boolean or null")

    if "uncertainty" in data and data.get("uncertainty") is not None:
        level = str(data.get("uncertainty") or "").strip().upper()
        if level not in ("LOW", "MEDIUM", "HIGH"):
            raise Stage2Error("uncertainty must be LOW, MEDIUM, or HIGH")
        data["uncertainty"] = level

    if "currency" not in data:
        raise Stage2Error("currency missing")
    _check_forbidden(data)

    # 加权现值不再信任模型算术：由服务端按与 Java 相同口径（逐项 6 位、最后 3 位 HALF_UP）复算
    recomputed = weighted_sum.quantize(Decimal("0.001"), rounding=ROUND_HALF_UP)
    if recomputed < bear_low or recomputed > bull_high:
        raise Stage2Error("weighted_value must lie within bear.low..bull.high")
    data["weighted_value"] = float(recomputed)

    flags: list[str] = []
    if any_band and any((hi - lo) / md > Decimal("1.0") for lo, md, hi in seen.values()):
        flags.append("range_too_wide")
    prob_tuple = [probs["bear"], probs["base"], probs["bull"]]
    if prob_tuple in ([Decimal(20), Decimal(60), Decimal(20)], [Decimal(25), Decimal(50), Decimal(25)]):
        flags.append("default_probabilities")
    if flags:
        data["quality_flags"] = flags
    return data


def _positive_scenario_decimal(raw: Any, label: str) -> Decimal:
    if isinstance(raw, bool):
        raise Stage2Error(f"{label} must be numeric")
    try:
        value = Decimal(str(raw))
    except (TypeError, ValueError, ArithmeticError) as exc:
        raise Stage2Error(f"{label} must be numeric") from exc
    if not value.is_finite() or value <= 0:
        raise Stage2Error(f"{label} must be a positive number (0 is a placeholder)")
    return value


class TwoStageValuationRunner:
    def __init__(self, llm_client, evidence_provider: Callable[[dict[str, Any]], Awaitable[list[dict[str, Any]]]] | None = None,
                 engine_version: str = "v2.0.0", max_repairs: int = 2,
                 llm_resolver: Callable[[dict[str, Any]], Awaitable[ResolvedLLM]] | None = None,
                 stage1_max_tokens: int | None = 4096, stage2_max_tokens: int | None = 2048,
                 stage1_thinking: bool = False,
                 tool_loop: Callable[[dict[str, Any], Any], Awaitable[EvidenceBundle]] | None = None) -> None:
        self._llm = llm_client
        self._evidence_provider = evidence_provider
        # O-01: 显式选择 AGENT 取证时，用有界 tool loop 替代静态预取；
        # 未配置时静默回退到静态路径，保证旧任务行为不变。
        self._tool_loop = tool_loop
        self._engine_version = engine_version
        self._max_repairs = max_repairs
        self._llm_resolver = llm_resolver or make_task_resolver(llm_client)
        # 输出长度支持配置；传 None 或 <= 0 表示不限制（由模型自身上限决定）。
        # Ark/DeepSeek 模型的 thinking token 计入 max_tokens，估值链路默认关闭 thinking。
        self._stage1_max_tokens = (None if stage1_max_tokens is None or int(stage1_max_tokens) <= 0
                                   else max(200, int(stage1_max_tokens)))
        self._stage2_max_tokens = (None if stage2_max_tokens is None or int(stage2_max_tokens) <= 0
                                   else max(200, int(stage2_max_tokens)))
        self._stage1_thinking = bool(stage1_thinking)

    async def run(self, task: dict[str, Any], cancel_check: Callable[[str], Awaitable[bool]] | None = None) -> dict[str, Any]:
        started = time.perf_counter()
        prompt_tokens = 0
        completion_tokens = 0
        repairs = 0
        model_used = ""
        mode = normalize_mode(task.get("valuationMode"))
        report: dict[str, Any] = {
            "total": 0, "counts": {}, "errors": [], "skipped": [], "degraded": False,
        }

        def build(status: str, **extra: Any) -> dict[str, Any]:
            event = {
                "subTaskId": task.get("subTaskId"),
                "batchId": task.get("batchId"),
                "userId": task.get("userId"),
                "market": task.get("market"),
                "secid": task.get("secid"),
                "stockName": task.get("stockName"),
                "engineVersion": task.get("engineVersion") or self._engine_version,
                "aiSource": task.get("aiSource", "SITE"),
                "valuationMode": mode,
                "evidenceMode": str(task.get("evidenceMode") or "PIPELINE").upper(),
                "status": status,
                "structureStatus": "DEGRADED_TEXT_ONLY",
                "valuation": None,
                "fullReportMd": "",
                "citations": [],
                "evidenceReport": report,
                "modelUsed": model_used,
                "repairAttempts": repairs,
                "promptTokens": prompt_tokens,
                "completionTokens": completion_tokens,
                "latencyMs": int((time.perf_counter() - started) * 1000),
                "cached": False,
            }
            event.update(extra)
            return event

        async def cancelled() -> bool:
            if cancel_check is None:
                return False
            return bool(await cancel_check(str(task.get("batchId", ""))))

        def accumulate(response: LLMResponse) -> None:
            nonlocal prompt_tokens, completion_tokens, model_used
            prompt_tokens += response.prompt_tokens
            completion_tokens += response.completion_tokens
            if response.model:
                model_used = response.model

        try:
            if await cancelled():
                return build("CANCELLED", errorCode="TASK_CANCELLED")

            try:
                resolved = await self._llm_resolver(task)
            except ByokProfileError as exc:
                return build("FAILED", errorCode=exc.code, errorMessage=str(exc))
            llm = resolved.client
            if resolved.model_name:
                model_used = resolved.model_name

            tier = "fast" if mode == "QUICK" else "strong"
            evidence_llm = bind_llm_route(llm, tier)
            bundle = await self._resolve_evidence(task, evidence_llm)
            report = bundle.report
            usage = report.get("tokens") if isinstance(report, dict) else None
            if isinstance(usage, dict):
                # tool loop 多轮消耗的 token 也要计入任务成本，否则成本面板会少算
                prompt_tokens += int(usage.get("promptTokens") or 0)
                completion_tokens += int(usage.get("completionTokens") or 0)
            evidence = bundle.prompt_items()

            stage1_thinking = mode == COMPREHENSIVE and resolved.thinking_enabled and self._stage1_thinking
            stage1 = await bind_llm_route(llm, tier).chat(
                build_stage1_messages(task, evidence, mode),
                streaming=False, web_search=resolved.web_search_enabled,
                thinking=stage1_thinking, disable_thinking=not stage1_thinking,
                deadline_epoch_ms=task.get("deadlineEpochMs"),
                max_tokens=self._stage1_max_tokens,
            )
            accumulate(stage1)
            stage1_text = stage1.content.strip()
            if not stage1_text:
                # 输出被 max_tokens 截断（如 thinking 占满预算）时不能误判成「证据不足」
                return build("FAILED", errorCode="STAGE1_EMPTY",
                             errorMessage=f"Stage 1 未返回可用纪要（finish_reason={stage1.finish_reason or 'unknown'}）")
            if "<tool_call" in stage1_text.lower() or "dsml|" in stage1_text.lower():
                return build("FAILED", errorCode="STAGE1_INCOMPLETE",
                             errorMessage="Stage 1 停留在未执行的工具调用文本，未生成估值报告")
            if "EVIDENCE_INSUFFICIENT" in stage1_text:
                return build("FAILED", errorCode="EVIDENCE_INSUFFICIENT",
                             errorMessage=f"Stage 1 无有效证据（{summarize_report(report)}），拒绝生成估值")
            stage1_text = normalize_stage1_citations(stage1_text, evidence)

            if await cancelled():
                return build("CANCELLED", errorCode="TASK_CANCELLED", fullReportMd=stage1_text)

            parsed: dict[str, Any] | None = None
            repair_reason: str | None = None
            for attempt in range(self._max_repairs + 1):
                if attempt > 0:
                    repairs += 1
                if await cancelled():
                    return build("CANCELLED", errorCode="TASK_CANCELLED", fullReportMd=stage1_text)
                response2 = await bind_llm_route(llm, "strong").chat(
                    build_stage2_messages(stage1_text, evidence, repair_reason, mode),
                    streaming=False, web_search=False, thinking=False, disable_thinking=True,
                    deadline_epoch_ms=task.get("deadlineEpochMs"),
                    max_tokens=self._stage2_max_tokens,
                )
                accumulate(response2)
                try:
                    if not response2.content.strip() and response2.finish_reason == "length":
                        raise Stage2Error("输出被长度上限截断，请输出更精简的 JSON")
                    parsed = parse_stage2_json(response2.content)
                    break
                except Stage2Error as exc:
                    repair_reason = str(exc)

            if parsed is None:
                return build("PARTIAL_DEGRADED", structureStatus="DEGRADED_TEXT_ONLY",
                             fullReportMd=stage1_text, errorCode="STAGE2_PARSE_FAILED",
                             errorMessage=repair_reason or "stage2 parse failed",
                             citations=enriched_citations(None, evidence, report))

            citations = enriched_citations(parsed.get("citations"), evidence, report)
            return build("SUCCEEDED", structureStatus="OK", valuation=parsed,
                         fullReportMd=stage1_text, citations=citations)
        except LLMError as exc:
            return build("FAILED", errorCode="LLM_ERROR", errorMessage=str(exc))
        except Exception as exc:  # defensive: never crash the consumer loop
            return build("FAILED", errorCode="INTERNAL_ERROR", errorMessage=str(exc))

    async def _resolve_evidence(self, task: dict[str, Any],
                                llm: Any = None) -> EvidenceBundle:
        """显式 AGENT 取证走有界 tool loop；否则沿用 Kafka 预置证据 / 静态编排。"""
        mode = str(task.get("evidenceMode") or "PIPELINE").strip().upper()
        if mode == "AGENT" and self._tool_loop is not None:
            try:
                bundle = await self._tool_loop(task, llm)
            except Exception as exc:  # noqa: BLE001 - 归因必须显式，不能静默变空证据
                return EvidenceBundle.empty({
                    "total": 0, "counts": {}, "errors": [f"tool_loop:{type(exc).__name__}"],
                    "skipped": [], "degraded": True,
                })
            return normalize_bundle(bundle, task)
        raw = task.get("evidence")
        if raw:
            return normalize_bundle(raw, task)
        if self._evidence_provider is None:
            return EvidenceBundle.empty({
                "total": 0, "counts": {}, "errors": [],
                "skipped": ["evidence_provider:not_configured"], "degraded": True,
            })
        try:
            bundle = await self._evidence_provider(task)
        except Exception as exc:  # noqa: BLE001 - 证据失败必须显式记录
            return EvidenceBundle.empty({
                "total": 0, "counts": {}, "errors": [f"evidence_provider:{type(exc).__name__}"],
                "skipped": [], "degraded": True,
            })
        return normalize_bundle(bundle, task)
