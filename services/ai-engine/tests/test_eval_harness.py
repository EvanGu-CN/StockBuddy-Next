"""The fixed 30-case eval harness must be deterministic and stay read-only on watchlists."""
import json

import pytest

from core.llm_client import LLMResponse
from eval.run_eval import CaseResult, EvalHarness, _aggregate, contract_ok, run_eval, select_cases
from tests.conftest import post_json


def _case_result(**overrides) -> CaseResult:
    base = dict(
        market="A_SHARE", secid="1.600519", stock_name="贵州茅台", category="CONSUMER",
        status="SUCCEEDED", structure_status="OK", latency_ms=10, prompt_tokens=200,
        completion_tokens=100, weighted_value="300.000", citation_coverage=100.0,
        citation_count=2, numeric_mismatch=0, refunded=False,
        refused_expected=False, refused=False, contract_ok=True, evidence_count=2,
        cited_count=2, valuation_citation_coverage=100.0,
    )
    base.update(overrides)
    return CaseResult(**base)


@pytest.mark.asyncio
async def test_eval_harness_runs_all_thirty_fixed_cases():
    harness = EvalHarness()

    results = await harness.run()
    summary = _aggregate(results)

    assert len(results) == 30
    assert summary["total"] == 30
    assert summary["ok"] == 28
    assert summary["failed"] == 2
    assert summary["refunded"] == 2
    # 成功率只统计「应成功」的 28 只；2 只拒答用例单独用拒答正确率衡量
    assert summary["success_rate"] == 100.0
    assert summary["expected_refusals"] == 2
    assert summary["correct_refusals"] == 2
    assert summary["false_refusals"] == 0
    assert summary["refusal_accuracy"] == 100.0
    assert summary["false_refusal_rate"] == 0.0
    assert summary["contract_attempts"] == 28
    assert summary["contract_pass_rate"] == 100.0
    assert summary["citation_coverage"] == 100.0
    assert summary["valuation_citation_coverage"] == 100.0
    assert summary["refund_rate"] == 6.67
    assert summary["numeric_mismatch_total"] == 2
    # 28 例两阶段（300 tokens）+ 2 例仅 Stage 1（160 tokens）
    assert summary["avg_prompt_tokens"] == 195
    assert summary["avg_completion_tokens"] == 96
    assert summary["avg_total_tokens"] == 291


@pytest.mark.asyncio
async def test_run_eval_returns_metrics_without_writing():
    summary = await run_eval(persist=False, write_report=False)

    assert summary["total"] == 30
    assert summary["persisted"] is False
    assert summary["report_path"] == ""
    assert summary["success_rate"] == 100.0
    assert summary["refusal_accuracy"] == 100.0
    assert summary["contract_pass_rate"] == 100.0
    assert summary["elapsed_ms"] >= 0


def test_contract_ok_reuses_stage2_self_check():
    valid = {
        "currency": "CNY",
        "scenarios": [
            {"name": "bear", "value": "120", "probability": 25},
            {"name": "base", "value": "150", "probability": 50},
            {"name": "bull", "value": "180", "probability": 25},
        ],
        "weighted_value": "150.0",
    }

    assert contract_ok(valid) is True
    zero_value = {**valid, "scenarios": [
        {"name": "bear", "value": "0", "probability": 25},
        {"name": "base", "value": "150", "probability": 50},
        {"name": "bull", "value": "180", "probability": 25},
    ]}
    assert contract_ok(zero_value) is False
    bad_probability = {**valid, "scenarios": [
        {"name": "bear", "value": "120", "probability": 30},
        {"name": "base", "value": "150", "probability": 50},
        {"name": "bull", "value": "180", "probability": 30},
    ]}
    assert contract_ok(bad_probability) is False
    assert contract_ok(None) is False


def test_aggregate_separates_false_refusals_from_expected_ones():
    results = [
        _case_result(),
        # 正常用例被误拒：误拒率上升、成功率下降
        _case_result(status="FAILED", structure_status="FAILED", refunded=True, refused=True,
                     contract_ok=None, weighted_value=None, evidence_count=0, cited_count=0,
                     valuation_citation_coverage=None),
        # 应当拒答但模型给了估值：拒答正确率下降
        _case_result(refused_expected=True, refused=False),
    ]

    summary = _aggregate(results)

    assert summary["expected_refusals"] == 1
    assert summary["correct_refusals"] == 0
    assert summary["false_refusals"] == 1
    assert summary["refusal_accuracy"] == 0.0
    assert summary["false_refusal_rate"] == 50.0
    assert summary["success_rate"] == 50.0
    assert summary["contract_attempts"] == 2
    assert summary["contract_pass_rate"] == 100.0


@pytest.mark.asyncio
async def test_eval_marks_numeric_mismatch_and_a_h_isolation():
    harness = EvalHarness()
    cases = {(case["market"], case["secid"]): case for case in harness.cases}

    mismatch_a, _ = await harness.run_case(cases[("A_SHARE", "1.600028")])
    mismatch_hk, _ = await harness.run_case(cases[("HK_STOCK", "116.09988")])
    same_company_a, _ = await harness.run_case(cases[("A_SHARE", "1.601318")])
    same_company_hk, _ = await harness.run_case(cases[("HK_STOCK", "116.02318")])

    assert mismatch_a.numeric_mismatch == 1
    assert mismatch_hk.numeric_mismatch == 1
    # 同一家公司 A/H 两个实体各自独立评测，互不覆盖
    assert same_company_a.market == "A_SHARE"
    assert same_company_hk.market == "HK_STOCK"
    assert same_company_a.secid != same_company_hk.secid


def test_internal_eval_endpoint_runs_dry_with_hmac(client):
    response = post_json(client, "/internal/v1/eval/run", {"persist": False}, {})

    assert response.status_code == 200
    data = response.json()
    assert data["total"] == 30
    assert data["success_rate"] == 100.0
    assert data["refusal_accuracy"] == 100.0
    assert data["contract_pass_rate"] == 100.0
    assert data["persisted"] is False


def test_internal_eval_endpoint_rejects_unsigned_requests(client):
    response = client.post("/internal/v1/eval/run", json={"persist": False})

    assert response.status_code == 401


def test_select_cases_preserves_refusals_and_both_markets():
    harness = EvalHarness()
    subset = select_cases(harness.cases, limit=6)

    assert len(subset) == 6
    assert sum(1 for item in subset if item.get("force_failure")) == 2
    assert any(item["market"] == "A_SHARE" and not item.get("force_failure") for item in subset)
    assert any(item["market"] == "HK_STOCK" and not item.get("force_failure") for item in subset)


@pytest.mark.asyncio
async def test_live_eval_passes_empty_evidence_to_refusals_and_compares_repair_strategy():
    class _StrategyStubLLM:
        def __init__(self) -> None:
            self.calls = 0

        async def chat(self, messages, **_kwargs):
            self.calls += 1
            user_prompt = "\n".join(str(m.get("content", "")) for m in messages)
            if self.calls == 1:
                if "无预置 RAG 证据" in user_prompt:
                    return LLMResponse("EVIDENCE_INSUFFICIENT", prompt_tokens=50, completion_tokens=10,
                                       model="stub-live")
                return LLMResponse("Stage 1 结论 [1.600519-p1-c0]", prompt_tokens=100, completion_tokens=40,
                                   model="stub-live")
            if self.calls == 2:
                # 首次 Stage 2 故意违背 bear <= base <= bull，测试 baseline(0次修复) vs two_stage(自动修复)
                bad = json.dumps({
                    "currency": "CNY",
                    "scenarios": [
                        {"name": "bear", "value": 200, "probability": 25},
                        {"name": "base", "value": 150, "probability": 50},
                        {"name": "bull", "value": 300, "probability": 25},
                    ],
                })
                return LLMResponse(bad, prompt_tokens=70, completion_tokens=30, model="stub-live")
            fixed = json.dumps({
                "currency": "CNY",
                "data_as_of": "2024-12-31",
                "scenarios": [
                    {"name": "bear", "value": 120, "probability": 25, "rationale": "偏弱"},
                    {"name": "base", "value": 150, "probability": 50, "rationale": "基准"},
                    {"name": "bull", "value": 180, "probability": 25, "rationale": "乐观"},
                ],
                "uncertainty": "MEDIUM",
                "citations": [{"chunk_uid": "A_SHARE-1.600519-p1-c0", "note": "营收"}],
            }, ensure_ascii=False)
            return LLMResponse(fixed, prompt_tokens=90, completion_tokens=50, model="stub-live")

    baseline = await run_eval(
        persist=False, write_report=False, mode="LIVE", strategy="baseline",
        limit=4, concurrency=1, llm_factory=_StrategyStubLLM,
    )
    two_stage = await run_eval(
        persist=False, write_report=False, mode="LIVE", strategy="two_stage",
        limit=4, concurrency=1, llm_factory=_StrategyStubLLM,
    )

    assert baseline["mode"] == "LIVE"
    assert baseline["strategy"] == "baseline"
    assert baseline["refusal_accuracy"] == 100.0
    assert baseline["degraded"] > 0
    assert baseline["success_rate"] < two_stage["success_rate"]
    assert two_stage["success_rate"] == 100.0
    assert two_stage["avg_repair_attempts"] > 0.0
    assert two_stage["model_used"] == "stub-live"
