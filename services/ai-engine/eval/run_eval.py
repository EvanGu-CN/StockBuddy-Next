"""30-case A/H eval harness: DRY_RUN (scripted pipeline regression) & LIVE (real LLM comparison).

Metrics produced by one run (O-03 / P0-3):

* 成功率（只统计「应当成功」的用例）、拒答正确率与误拒率；
* 契约校验通过率（复用 Stage 2 自检，与 Java Validator 同口径的 Python 侧前置校验）；
* 引用覆盖率：研究 grounding + 估值证据被模型引用比例；
* 平均 token / 耗时 / 修复次数 / 退款率。

Usage:
    python -m eval.run_eval --no-db
    python -m eval.run_eval --live --limit 10 --strategy baseline --no-db
    python -m eval.run_eval --live --limit 10 --strategy two_stage --no-db

The harness only writes ``eval/reports/*.md`` and (optionally) ``ai_eval_runs`` /
``ai_eval_cases``. It never reads or writes ``stocks`` or ``stock_price_history``.
The retriever is an in-memory instance, so eval fixtures never pollute the real
Qdrant collection.
"""
from __future__ import annotations

import argparse
import asyncio
import json
import os
import statistics
import sys
import time
import uuid
from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
from pathlib import Path
from typing import Any, Callable

from agent.research_runner import ResearchRunner
from core.config import settings
from core.llm_client import LLMClient, LLMResponse
from core.llm_provider import ResolvedLLM
from rag.hybrid_retriever import HybridRetriever
from rag.table_chunker import ParsedChunk
from valuation.runner import Stage2Error, TwoStageValuationRunner, parse_stage2_json

DATASET_PATH = Path(__file__).with_name("cases_30.json")
REPORT_DIR = Path(__file__).with_name("reports")
DEFAULT_ENV_PATH = Path(__file__).resolve().parents[3] / "deploy" / ".env"

VALID_MODES = {"DRY_RUN", "LIVE"}
VALID_STRATEGIES = {"two_stage", "baseline"}

_RUN_LOCK = asyncio.Lock()


class EvalBusyError(RuntimeError):
    """Raised when a second eval run starts while one is still in flight."""


class ScriptedLLM:
    """Deterministic two-stage LLM double so DRY_RUN validates the pipeline, not the model."""

    def __init__(self, stage1_text: str, stage2_text: str) -> None:
        self._stage1 = stage1_text
        self._stage2 = stage2_text
        self._calls = 0

    async def chat(self, messages: list[dict[str, Any]], **_: Any) -> LLMResponse:
        self._calls += 1
        if self._calls == 1:
            return LLMResponse(self._stage1, prompt_tokens=120, completion_tokens=40,
                               model="eval-scripted")
        return LLMResponse(self._stage2, prompt_tokens=80, completion_tokens=60,
                           model="eval-scripted")


@dataclass
class CaseResult:
    market: str
    secid: str
    stock_name: str
    category: str
    status: str
    structure_status: str
    latency_ms: int
    prompt_tokens: int
    completion_tokens: int
    weighted_value: str | None
    citation_coverage: float
    citation_count: int
    numeric_mismatch: int
    refunded: bool
    # O-03 metrics
    refused_expected: bool = False
    refused: bool = False
    contract_ok: bool | None = None
    evidence_count: int = 0
    cited_count: int = 0
    valuation_citation_coverage: float | None = None
    repair_attempts: int = 0
    model_used: str = ""


def _load_dotenv_if_needed(env_path: Path = DEFAULT_ENV_PATH) -> None:
    """Load deploy/.env only for missing keys in LIVE mode; never logs secret values."""
    if not env_path.is_file():
        return
    for raw_line in env_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        key = key.strip()
        value = value.strip().strip('"').strip("'")
        if key and (key not in os.environ or not os.environ[key].strip()):
            os.environ[key] = value


def _default_live_llm_factory() -> LLMClient:
    _load_dotenv_if_needed()
    api_base = os.getenv("LLM_API_BASE") or settings.llm_api_base
    api_key = os.getenv("LLM_API_KEY") or settings.llm_api_key
    model = os.getenv("LLM_MODEL") or settings.llm_model
    return LLMClient(api_base=api_base, api_key=api_key, model=model, timeout_seconds=45.0)


def select_cases(cases: list[dict[str, Any]], limit: int | None = None) -> list[dict[str, Any]]:
    """Return all cases or a balanced subset preserving A/H stocks and refusal cases."""
    if limit is None or limit >= len(cases):
        return list(cases)
    if limit < 1:
        raise ValueError("limit 必须 >= 1")
    refusals = [case for case in cases if case.get("force_failure")]
    a_shares = [case for case in cases if not case.get("force_failure") and case.get("market") == "A_SHARE"]
    hk_stocks = [case for case in cases if not case.get("force_failure") and case.get("market") == "HK_STOCK"]

    selected: list[dict[str, Any]] = []
    for case in refusals:
        if len(selected) < limit:
            selected.append(case)
    idx_a = 0
    idx_hk = 0
    while len(selected) < limit and (idx_a < len(a_shares) or idx_hk < len(hk_stocks)):
        if idx_a < len(a_shares) and len(selected) < limit:
            selected.append(a_shares[idx_a])
            idx_a += 1
        if idx_hk < len(hk_stocks) and len(selected) < limit:
            selected.append(hk_stocks[idx_hk])
            idx_hk += 1
    return selected


def contract_ok(valuation: Any) -> bool:
    """Re-run the Stage 2 self-check: the same positive/order/probability/recompute rules.

    This is the Python-side contract gate; Java ``ValuationContractValidator`` remains the
    final authority in production. Measuring it here makes contract regressions visible in
    the offline baseline instead of only at runtime.
    """
    if not isinstance(valuation, dict):
        return False
    try:
        parse_stage2_json(json.dumps(valuation, ensure_ascii=False))
        return True
    except (Stage2Error, TypeError, ValueError):
        return False


def _stage2_json(case: dict[str, Any], chunk_uids: list[str]) -> str:
    base = (Decimal(str(case["revenue"])) * Decimal("0.2")).quantize(Decimal("0.001"))
    bear = (base * Decimal("0.85")).quantize(Decimal("0.001"))
    bull = (base * Decimal("1.15")).quantize(Decimal("0.001"))
    return json.dumps({
        "data_as_of": "2024-12-31",
        "currency": "CNY" if case["market"] == "A_SHARE" else "HKD",
        "scenarios": [
            {"name": "bear", "value": str(bear), "probability": 25, "rationale": "需求走弱、估值下修"},
            {"name": "base", "value": str(base), "probability": 50, "rationale": "基准假设"},
            {"name": "bull", "value": str(bull), "probability": 25, "rationale": "需求超预期"},
        ],
        "weighted_value": str(base),
        "citations": [{"chunk_uid": uid} for uid in chunk_uids],
        "uncertainty": "MEDIUM",
    }, ensure_ascii=False)


class EvalHarness:
    def __init__(self, *, mode: str = "DRY_RUN", strategy: str = "two_stage",
                 limit: int | None = None, concurrency: int = 3,
                 llm_factory: Callable[[], Any] | None = None) -> None:
        normalized_mode = (mode or "DRY_RUN").strip().upper()
        if normalized_mode not in VALID_MODES:
            raise ValueError(f"不支持的评测模式: {mode}")
        normalized_strategy = (strategy or "two_stage").strip().lower()
        if normalized_strategy not in VALID_STRATEGIES:
            raise ValueError(f"不支持的评测策略: {strategy}")

        all_cases = json.loads(DATASET_PATH.read_text(encoding="utf-8"))
        if len(all_cases) != 30:
            raise ValueError(f"固定用例集必须为 30 只，实际 {len(all_cases)}")
        self.mode = normalized_mode
        self.strategy = normalized_strategy
        self.concurrency = max(1, int(concurrency))
        self.cases = select_cases(all_cases, limit)
        self._llm_factory = llm_factory or _default_live_llm_factory

    def _build_chunks(self, case: dict[str, Any]) -> tuple[list[ParsedChunk], str, str]:
        market = case["market"]
        secid = case["secid"]
        revenue = str(case["revenue"])
        evidence_revenue = str(case.get("evidence_revenue", revenue))
        margin = str(case["margin"])
        pe = str(case.get("pe", "15.0"))
        fiscal = case.get("fiscal", "2024A")
        stock_name = case["stock_name"]
        currency = "CNY" if market == "A_SHARE" else "HKD"
        unit = "元" if market == "A_SHARE" else "港元"
        ref_value = (Decimal(str(revenue)) * Decimal("0.2")).quantize(Decimal("0.01"))

        if self.mode == "LIVE" and self.strategy == "baseline":
            # 基线策略：仅给一条未结构化、无年份与估值参考口径的粗糙摘要，且关闭修复循环
            chunks = [
                ParsedChunk(
                    f"{market}-{secid}-base-c0",
                    f"{stock_name} 营业收入 {evidence_revenue} 亿元，毛利率 {margin}%。",
                    1, "摘要", False, 18,
                ),
            ]
            return chunks, "OTHER", fiscal

        chunks = [
            ParsedChunk(
                f"{market}-{secid}-p1-c0",
                f"{stock_name} {fiscal} 营业收入 {evidence_revenue} 亿元，同比增长 12%，结算币种 {currency}。",
                1, "第三节 管理层讨论与分析", False, 28,
            ),
            ParsedChunk(
                f"{market}-{secid}-p2-c0",
                f"{stock_name} {fiscal} 毛利率 {margin}%，当前行业可比 PE {pe} 倍，"
                f"对应每股参考内含价值中枢约 {ref_value} {unit}。",
                2, "第三节 管理层讨论与分析", False, 34,
            ),
        ]
        return chunks, "ANNUAL_REPORT", "2024-12-31"

    async def run_case(self, case: dict[str, Any]) -> tuple[CaseResult, dict[str, Any]]:
        market = case["market"]
        secid = case["secid"]
        revenue = str(case["revenue"])
        margin = str(case["margin"])
        stock_name = case["stock_name"]
        currency = "CNY" if market == "A_SHARE" else "HKD"

        retriever = HybridRetriever()
        chunks, source_type, fiscal_period = self._build_chunks(case)
        retriever.upsert_chunks(
            chunks, market=market, secid=secid, user_id=None,
            source_type=source_type, fiscal_period=fiscal_period,
        )
        top_k = 1 if (self.mode == "LIVE" and self.strategy == "baseline") else 4
        hits = retriever.search(f"{stock_name} 营业收入 毛利率 估值", market, secid, top_k=top_k)
        chunk_uids = [hit["chunk_uid"] for hit in hits] or [chunk.chunk_uid for chunk in chunks]

        is_refusal = bool(case.get("force_failure"))
        if self.mode == "DRY_RUN":
            if is_refusal:
                stage1 = "EVIDENCE_INSUFFICIENT"
            else:
                stage1 = (f"# {stock_name} 研究\n"
                          f"- 营业收入证据 [{chunk_uids[0]}]\n"
                          f"- 毛利率证据 [{chunk_uids[-1]}]\n"
                          "结论：估值区间合理。")
            llm = ScriptedLLM(stage1, _stage2_json(case, chunk_uids))
            max_repairs = 2
            resolver = None
            task_evidence = hits
            valuation_mode = "COMPREHENSIVE"
        else:
            llm = self._llm_factory()
            max_repairs = 0 if self.strategy == "baseline" else 2

            async def _live_resolver(_task: dict[str, Any]) -> ResolvedLLM:
                return ResolvedLLM(
                    client=llm,
                    thinking_enabled=False,
                    web_search_enabled=False,
                    model_name=getattr(llm, "_model", "") or settings.llm_model,
                )

            resolver = _live_resolver
            # 拒答用例在 LIVE 模式下故意提供空证据，验证真实模型是否诚实拒答而非编造数字
            task_evidence = [] if is_refusal else hits
            valuation_mode = "QUICK"

        runner = TwoStageValuationRunner(
            llm,
            max_repairs=max_repairs,
            llm_resolver=resolver,
            stage1_max_tokens=700,
            stage2_max_tokens=600,
        )
        valuation_event = await runner.run({
            "subTaskId": f"eval-{secid}",
            "batchId": "eval",
            "userId": 0,
            "market": market,
            "secid": secid,
            "stockName": stock_name,
            "valuationMode": valuation_mode,
            "evidence": task_evidence,
            "deadlineEpochMs": int(time.time() * 1000) + 45000,
        })

        research_event = await ResearchRunner(retriever).run({
            "subTaskId": f"eval-r-{secid}",
            "batchId": "eval",
            "userId": 0,
            "market": market,
            "secid": secid,
            "stockName": stock_name,
            "methodType": "COMPANY_DEEP",
            "facts": {"营业收入": revenue, "毛利率": margin},
            "quoteSnapshot": {"latestPrice": "N/A", "currency": currency},
        })

        structure = ("OK" if valuation_event["status"] == "SUCCEEDED"
                     else "FAILED" if valuation_event["status"] == "FAILED"
                     else "DEGRADED_TEXT_ONLY")
        citation_items = (valuation_event.get("citations") or {}).get("items") or []
        cited_count = sum(1 for item in citation_items if isinstance(item, dict) and item.get("cited"))
        evidence_count = len(citation_items)
        valuation_coverage = (cited_count / evidence_count * 100) if evidence_count else None
        refused = (valuation_event["status"] == "FAILED"
                   and valuation_event.get("errorCode") == "EVIDENCE_INSUFFICIENT")
        contract_result: bool | None = None
        if valuation_event["status"] in {"SUCCEEDED", "PARTIAL_DEGRADED"}:
            contract_result = contract_ok(valuation_event.get("valuation"))
        result = CaseResult(
            market=market, secid=secid, stock_name=stock_name, category=case.get("category", "OTHER"),
            status=valuation_event["status"], structure_status=structure,
            latency_ms=int(valuation_event.get("latencyMs", 0)),
            prompt_tokens=int(valuation_event.get("promptTokens", 0)),
            completion_tokens=int(valuation_event.get("completionTokens", 0)),
            weighted_value=(valuation_event.get("valuation") or {}).get("weighted_value"),
            citation_coverage=float(research_event.get("groundingScore", 0.0)),
            citation_count=0 if is_refusal else len(chunk_uids),
            numeric_mismatch=int(research_event.get("numericMismatch", 0)),
            refunded=valuation_event["status"] in {"FAILED", "CANCELLED"},
            refused_expected=is_refusal,
            refused=refused,
            contract_ok=contract_result,
            evidence_count=evidence_count,
            cited_count=cited_count,
            valuation_citation_coverage=valuation_coverage,
            repair_attempts=int(valuation_event.get("repairAttempts", 0) or 0),
            model_used=str(valuation_event.get("modelUsed") or ""),
        )
        return result, valuation_event

    async def run(self) -> list[CaseResult]:
        total = len(self.cases)
        if self.mode == "DRY_RUN":
            results: list[CaseResult] = []
            for index, case in enumerate(self.cases, start=1):
                result, _ = await self.run_case(case)
                results.append(result)
                print(f"[{index:02d}/{total:02d}] {result.market:8s} {result.secid:10s} {result.stock_name:8s} "
                      f"{result.status:16s} cite={result.citation_coverage:.0f}% mismatch={result.numeric_mismatch}")
            return results

        sem = asyncio.Semaphore(self.concurrency)
        ordered: list[CaseResult | None] = [None] * total

        async def _worker(idx: int, case: dict[str, Any]) -> None:
            async with sem:
                try:
                    result, _ = await self.run_case(case)
                except Exception:
                    result = CaseResult(
                        market=case["market"], secid=case["secid"],
                        stock_name=case["stock_name"], category=case.get("category", "OTHER"),
                        status="FAILED", structure_status="FAILED",
                        latency_ms=0, prompt_tokens=0, completion_tokens=0,
                        weighted_value=None, citation_coverage=0.0, citation_count=0,
                        numeric_mismatch=0, refunded=True,
                        refused_expected=bool(case.get("force_failure")), refused=False,
                        contract_ok=None,
                    )
                ordered[idx] = result
                val_cite = (f"{result.valuation_citation_coverage:.0f}%"
                            if result.valuation_citation_coverage is not None else "—")
                print(f"[{idx + 1:02d}/{total:02d}] {result.market:8s} {result.secid:10s} {result.stock_name:8s} "
                      f"{result.status:16s} val_cite={val_cite} repairs={result.repair_attempts} "
                      f"lat={result.latency_ms}ms")

        await asyncio.gather(*(_worker(idx, case) for idx, case in enumerate(self.cases)))
        return [item for item in ordered if item is not None]


def _aggregate(results: list[CaseResult], *, mode: str = "DRY_RUN",
               strategy: str = "two_stage") -> dict[str, Any]:
    total = len(results)
    ok = sum(1 for item in results if item.status == "SUCCEEDED")
    degraded = sum(1 for item in results if item.status == "PARTIAL_DEGRADED")
    failed = total - ok - degraded
    refunded = sum(1 for item in results if item.refunded)
    coverage = statistics.fmean(item.citation_coverage for item in results) if results else 0.0

    expected_refusals = sum(1 for item in results if item.refused_expected)
    correct_refusals = sum(1 for item in results if item.refused_expected and item.refused)
    false_refusals = sum(1 for item in results if not item.refused_expected and item.refused)
    non_refusal_cases = total - expected_refusals
    ok_non_refusal = sum(1 for item in results
                         if item.status == "SUCCEEDED" and not item.refused_expected)
    structured = [item for item in results
                  if item.status in {"SUCCEEDED", "PARTIAL_DEGRADED"}]
    contract_passed = sum(1 for item in structured if item.contract_ok)
    valuation_coverages = [item.valuation_citation_coverage for item in results
                           if item.valuation_citation_coverage is not None]
    models = sorted({item.model_used for item in results if item.model_used})

    return {
        "mode": mode,
        "strategy": strategy,
        "model_used": models[0] if len(models) == 1 else (",".join(models) if models else ""),
        "total": total,
        "ok": ok,
        "degraded": degraded,
        "failed": failed,
        "refunded": refunded,
        # 成功率只统计「应当成功」的用例；拒答用例单独用拒答正确率衡量
        "success_cases": ok_non_refusal,
        "success_rate": round(ok_non_refusal / non_refusal_cases * 100, 2) if non_refusal_cases else 0.0,
        "degraded_rate": round(degraded / total * 100, 2) if total else 0.0,
        "refund_rate": round(refunded / total * 100, 2) if total else 0.0,
        "expected_refusals": expected_refusals,
        "correct_refusals": correct_refusals,
        "false_refusals": false_refusals,
        "refusal_accuracy": round(correct_refusals / expected_refusals * 100, 2) if expected_refusals else 100.0,
        "false_refusal_rate": round(false_refusals / non_refusal_cases * 100, 2) if non_refusal_cases else 0.0,
        "contract_attempts": len(structured),
        "contract_pass_rate": round(contract_passed / len(structured) * 100, 2) if structured else 0.0,
        "citation_coverage": round(coverage, 2),
        "valuation_citation_coverage": round(statistics.fmean(valuation_coverages), 2) if valuation_coverages else 0.0,
        "avg_repair_attempts": round(statistics.fmean(item.repair_attempts for item in results), 2) if results else 0.0,
        "avg_latency_ms": round(statistics.fmean(item.latency_ms for item in results)) if results else 0,
        "avg_prompt_tokens": round(statistics.fmean(item.prompt_tokens for item in results)) if results else 0,
        "avg_completion_tokens": round(statistics.fmean(item.completion_tokens for item in results)) if results else 0,
        "avg_total_tokens": round(statistics.fmean(
            item.prompt_tokens + item.completion_tokens for item in results)) if results else 0,
        "numeric_mismatch_total": sum(item.numeric_mismatch for item in results),
    }


def _write_report(results: list[CaseResult], summary: dict[str, Any]) -> Path:
    REPORT_DIR.mkdir(parents=True, exist_ok=True)
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    mode = summary.get("mode", "DRY_RUN")
    strategy = summary.get("strategy", "two_stage")
    suffix = f"-{mode.lower()}-{strategy}" if mode == "LIVE" else ""
    path = REPORT_DIR / f"eval-{stamp}{suffix}.md"
    mode_desc = (f"LIVE 真实模型（{summary.get('model_used') or settings.llm_model}，策略={strategy}）"
                 if mode == "LIVE"
                 else "DRY_RUN 本地脚本化 LLM（Pipeline 回归）")
    latency_note = "真实网络 + 模型推理耗时" if mode == "LIVE" else "本地脚本化 LLM，不含真实网络耗时"
    lines = [
        f"# StockBuddy Next · {summary['total']} 股 Eval 报告（{mode} / {strategy}）",
        "",
        f"- 运行时间：{datetime.now().isoformat(timespec='seconds')}",
        f"- 评测模式：{mode_desc}",
        f"- 数据集：固定 30 股 A/H 用例集抽取 {summary['total']} 条（synthetic fixtures）",
        "- 约束：仅写入 eval 报告与 ai_eval_* 表，**不修改任何用户真实自选档位**",
        "",
        "## 汇总",
        "",
        "| 指标 | 数值 |",
        "| --- | --- |",
        f"| 用例数 | {summary['total']}（拒答用例 {summary['expected_refusals']}） |",
        f"| 成功率（应成功用例） | {summary['success_rate']}% |",
        f"| 拒答正确率 | {summary['refusal_accuracy']}%（{summary['correct_refusals']}/{summary['expected_refusals']}） |",
        f"| 误拒率 | {summary['false_refusal_rate']}%（{summary['false_refusals']} 例） |",
        f"| 契约校验通过率 | {summary['contract_pass_rate']}%（{summary['contract_attempts']} 次结构化输出） |",
        f"| 降级率 | {summary['degraded_rate']}% |",
        f"| 退款率 | {summary['refund_rate']}% |",
        f"| 平均修复次数 | {summary['avg_repair_attempts']} |",
        f"| 平均延迟 | {summary['avg_latency_ms']} ms（{latency_note}） |",
        f"| 平均 Total Tokens | {summary['avg_total_tokens']}（Prompt {summary['avg_prompt_tokens']} / Completion {summary['avg_completion_tokens']}） |",
        f"| 研究引用覆盖率 | {summary['citation_coverage']}% |",
        f"| 估值证据引用覆盖率 | {summary['valuation_citation_coverage']}% |",
        f"| 数值偏差合计 | {summary['numeric_mismatch_total']} |",
        "",
        "## 逐股明细",
        "",
        "| # | 市场 | secid | 名称 | 状态 | 拒答预期/实际 | 契约 | 修复 | 加权估值 | 引用覆盖 | 延迟(ms) |",
        "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for index, item in enumerate(results, start=1):
        refusal = f"{'是' if item.refused_expected else '否'}/{'是' if item.refused else '否'}"
        contract_label = "—" if item.contract_ok is None else ("通过" if item.contract_ok else "失败")
        coverage_label = ("—" if item.valuation_citation_coverage is None
                          else f"{item.valuation_citation_coverage:.0f}%(估值) / {item.citation_coverage:.0f}%(研究)")
        lines.append(
            f"| {index} | {item.market} | {item.secid} | {item.stock_name} | {item.status} | "
            f"{refusal} | {contract_label} | {item.repair_attempts} | {item.weighted_value or '—'} | "
            f"{coverage_label} | {item.latency_ms} |"
        )
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return path


def _persist(results: list[CaseResult], summary: dict[str, Any]) -> bool:
    try:
        import pymysql
    except Exception as exc:  # pragma: no cover
        print(f"[warn] pymysql unavailable, skip DB persistence: {exc}")
        return False
    run_uid = "eval-" + uuid.uuid4().hex[:16]
    started = datetime.now()
    mode = summary.get("mode", "DRY_RUN")
    strategy = summary.get("strategy", "two_stage")
    dataset_name = "fixed-30-a-h" if summary["total"] == 30 else f"fixed-30-a-h-n{summary['total']}"
    try:
        connection = pymysql.connect(
            host=settings.mysql_host, port=settings.mysql_port,
            user=settings.mysql_user, password=settings.mysql_password,
            database=settings.mysql_database, charset="utf8mb4", autocommit=True,
        )
        with connection.cursor() as cursor:
            cursor.execute(
                "INSERT INTO ai_eval_runs (run_uid, mode, strategy, dataset_name, engine_version, status, "
                "total_cases, ok_cases, degraded_cases, failed_cases, avg_latency_ms, avg_prompt_tokens, "
                "avg_completion_tokens, citation_coverage, success_rate, refused_cases, "
                "expected_refusal_cases, refusal_accuracy, false_refusal_rate, contract_pass_rate, "
                "valuation_citation_coverage, avg_total_tokens, summary_json, started_at, finished_at) "
                "VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)",
                (run_uid, mode, strategy, dataset_name, settings.engine_version, "DONE",
                 summary["total"], summary["ok"], summary["degraded"], summary["failed"],
                 summary["avg_latency_ms"], summary["avg_prompt_tokens"], summary["avg_completion_tokens"],
                 Decimal(str(summary["citation_coverage"])), Decimal(str(summary["success_rate"])),
                 summary["correct_refusals"], summary["expected_refusals"],
                 Decimal(str(summary["refusal_accuracy"])), Decimal(str(summary["false_refusal_rate"])),
                 Decimal(str(summary["contract_pass_rate"])),
                 Decimal(str(summary["valuation_citation_coverage"])),
                 summary["avg_total_tokens"],
                 json.dumps(summary, ensure_ascii=False),
                 started, datetime.now()),
            )
            for item in results:
                cursor.execute(
                    "INSERT INTO ai_eval_cases (run_uid, market, secid, stock_name, category, "
                    "structure_status, latency_ms, prompt_tokens, completion_tokens, repair_attempts, "
                    "degraded, weighted_value, citation_count, score) "
                    "VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)",
                    (run_uid, item.market, item.secid, item.stock_name, item.category,
                     item.structure_status, item.latency_ms, item.prompt_tokens, item.completion_tokens,
                     item.repair_attempts, 1 if item.structure_status == "DEGRADED_TEXT_ONLY" else 0,
                     Decimal(item.weighted_value) if item.weighted_value else None,
                     item.citation_count,
                     Decimal(str(item.citation_coverage))),
                )
        connection.close()
        print(f"[ok] persisted eval run {run_uid} to {settings.mysql_database}")
        return True
    except Exception as exc:
        print(f"[warn] mysql persistence skipped: {exc}")
        return False


async def run_eval(persist: bool = True, write_report: bool = True, *,
                   mode: str = "DRY_RUN", strategy: str = "two_stage",
                   limit: int | None = None, concurrency: int = 3,
                   llm_factory: Callable[[], Any] | None = None) -> dict[str, Any]:
    """Run the eval harness once and return the summary.

    A single in-process lock prevents two concurrent runs (manual CLI + UI button) from
    interleaving DB writes. ``persist=False`` / ``write_report=False`` are used by tests
    and pre-release dry runs.
    """
    if _RUN_LOCK.locked():
        raise EvalBusyError("离线评测正在运行，请稍后再试")
    async with _RUN_LOCK:
        started = time.perf_counter()
        harness = EvalHarness(
            mode=mode, strategy=strategy, limit=limit,
            concurrency=concurrency, llm_factory=llm_factory,
        )
        results = await harness.run()
        summary = _aggregate(results, mode=harness.mode, strategy=harness.strategy)
        report_path = str(_write_report(results, summary)) if write_report else ""
        persisted = _persist(results, summary) if persist else False
        summary["persisted"] = persisted
        summary["report_path"] = report_path
        summary["elapsed_ms"] = int((time.perf_counter() - started) * 1000)
        return summary


async def async_main(no_db: bool, live: bool, strategy: str,
                     limit: int | None, concurrency: int) -> int:
    mode = "LIVE" if live else "DRY_RUN"
    summary = await run_eval(
        persist=not no_db,
        mode=mode,
        strategy=strategy,
        limit=limit,
        concurrency=concurrency,
    )
    print("\n=== Eval Summary ===")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    print(f"[ok] report: {summary['report_path']}")
    print(f"[ok] elapsed {summary['elapsed_ms']} ms")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="30-case A/H eval harness (DRY_RUN / LIVE)")
    parser.add_argument("--no-db", action="store_true", help="skip ai_eval_* MySQL persistence")
    parser.add_argument("--live", action="store_true", help="run against the real configured LLM")
    parser.add_argument("--strategy", choices=sorted(VALID_STRATEGIES), default="two_stage",
                        help="two_stage (full evidence + repair) or baseline (coarse + no repair)")
    parser.add_argument("--limit", type=int, default=None,
                        help="balanced subset size preserving A/H and refusal cases")
    parser.add_argument("--concurrency", type=int, default=3,
                        help="concurrent LLM calls in LIVE mode")
    args = parser.parse_args()
    return asyncio.run(async_main(args.no_db, args.live, args.strategy, args.limit, args.concurrency))


if __name__ == "__main__":
    sys.exit(main())
