import json

from core.llm_client import LLMResponse
from valuation.runner import (
    TwoStageValuationRunner,
    enriched_citations,
    normalize_stage1_citations,
    parse_stage2_json,
)

TASK = {
    "subTaskId": "st-1",
    "batchId": "batch-1",
    "userId": 1,
    "market": "A_SHARE",
    "secid": "1.600519",
    "stockName": "贵州茅台",
    "aiSource": "SITE",
    "engineVersion": "v2.0.0-test",
}

VALID_VALUATION = {
    "company": "贵州茅台",
    "currency": "CNY",
    "data_as_of": "2025-12-31",
    "scenarios": [
        {"name": "bear", "value": 1200, "probability": 25, "rationale": "需求下滑"},
        {"name": "base", "value": 1500, "probability": 50, "rationale": "稳健增长"},
        {"name": "bull", "value": 1800, "probability": 25, "rationale": "提价超预期"},
    ],
    "weighted_value": 1500.0,
    "uncertainty": "MEDIUM",
    "citations": [{"chunk_uid": "chunk-1", "note": "2024 年报"}],
}


class FakeLLM:
    def __init__(self, responses):
        self.responses = list(responses)
        self.calls = []

    async def chat(self, messages, **kwargs):
        self.calls.append({"messages": messages, **kwargs})
        if not self.responses:
            raise AssertionError("unexpected extra LLM call")
        return self.responses.pop(0)


def response(content: str, prompt: int = 100, completion: int = 50) -> LLMResponse:
    return LLMResponse(content=content, prompt_tokens=prompt, completion_tokens=completion, model="test-model")


async def test_successful_two_stage_run_accumulates_usage():
    llm = FakeLLM([
        response("Stage1 研究纪要 [chunk-1]", 120, 80),
        response(json.dumps(VALID_VALUATION, ensure_ascii=False), 200, 100),
    ])
    runner = TwoStageValuationRunner(llm)

    event = await runner.run(TASK)

    assert event["status"] == "SUCCEEDED"
    assert event["structureStatus"] == "OK"
    assert event["valuation"]["weighted_value"] == 1500.0
    assert event["promptTokens"] == 320
    assert event["completionTokens"] == 180
    assert event["repairAttempts"] == 0
    citations = event["citations"]
    assert citations["items"][0]["chunk_uid"] == "chunk-1"
    assert citations["items"][0]["cited"] is True
    assert citations["report"]["total"] == 0
    assert event["valuationMode"] == "COMPREHENSIVE"


async def test_quick_mode_uses_light_prompt_and_disables_thinking():
    llm = FakeLLM([
        response("快速复核纪要 [chunk-1]"),
        response(json.dumps(VALID_VALUATION, ensure_ascii=False)),
    ])
    runner = TwoStageValuationRunner(llm)

    event = await runner.run({**TASK, "valuationMode": "QUICK"})

    assert event["status"] == "SUCCEEDED"
    assert event["valuationMode"] == "QUICK"
    assert "快速复核" in llm.calls[0]["messages"][0]["content"]
    assert llm.calls[0]["thinking"] is False
    assert llm.calls[1]["thinking"] is False


async def test_invalid_stage2_is_repaired_with_error_reason():
    llm = FakeLLM([
        response("Stage1 纪要"),
        response("这不是 JSON"),
        response(json.dumps(VALID_VALUATION, ensure_ascii=False)),
    ])
    runner = TwoStageValuationRunner(llm)

    event = await runner.run(TASK)

    assert event["status"] == "SUCCEEDED"
    assert event["repairAttempts"] == 1
    repair_messages = llm.calls[2]["messages"]
    assert any("上一次输出不合法" in message["content"] for message in repair_messages)


async def test_forbidden_price_levels_trigger_repair():
    invalid = dict(VALID_VALUATION)
    invalid["buy_price_1"] = 1200
    llm = FakeLLM([
        response("Stage1 纪要"),
        response(json.dumps(invalid, ensure_ascii=False)),
        response(json.dumps(VALID_VALUATION, ensure_ascii=False)),
    ])
    runner = TwoStageValuationRunner(llm)

    event = await runner.run(TASK)

    assert event["status"] == "SUCCEEDED"
    assert event["repairAttempts"] == 1


async def test_unparseable_stage2_degrades_to_text_only_after_two_repairs():
    llm = FakeLLM([
        response("Stage1 纪要"),
        response("bad-1"),
        response("bad-2"),
        response("bad-3"),
    ])
    runner = TwoStageValuationRunner(llm)

    event = await runner.run(TASK)

    assert event["status"] == "PARTIAL_DEGRADED"
    assert event["structureStatus"] == "DEGRADED_TEXT_ONLY"
    assert event["repairAttempts"] == 2
    assert event["fullReportMd"] == "Stage1 纪要"


async def test_cancellation_interrupts_before_any_llm_call():
    llm = FakeLLM([])
    runner = TwoStageValuationRunner(llm)

    async def cancelled(_batch_id: str) -> bool:
        return True

    event = await runner.run(TASK, cancel_check=cancelled)

    assert event["status"] == "CANCELLED"
    assert event["errorCode"] == "TASK_CANCELLED"
    assert llm.calls == []


async def test_stage1_without_evidence_is_refused():
    llm = FakeLLM([response("EVIDENCE_INSUFFICIENT")])
    runner = TwoStageValuationRunner(llm)

    event = await runner.run(TASK)

    assert event["status"] == "FAILED"
    assert event["errorCode"] == "EVIDENCE_INSUFFICIENT"


async def test_evidence_provider_reaches_stage1_prompt_and_event():
    from evidence.bundle import EvidenceBundle, EvidenceItem

    item = EvidenceItem(chunk_uid="fund:1", source_type="FUNDAMENTALS", trust_level="FILED",
                        title="财报快照", content="营业收入=100", market="A_SHARE",
                        secid="1.600519", as_of="2025-09-30")
    bundle = EvidenceBundle(items=(item,), report={
        "total": 1, "counts": {"FUNDAMENTALS": 1}, "errors": [], "skipped": [], "degraded": False,
    })

    async def provider(_task):
        return bundle

    llm = FakeLLM([
        response("Stage1 纪要 [fund:1]"),
        response(json.dumps(VALID_VALUATION, ensure_ascii=False)),
    ])
    runner = TwoStageValuationRunner(llm, evidence_provider=provider)

    event = await runner.run(TASK)

    assert event["status"] == "SUCCEEDED"
    prompt = llm.calls[0]["messages"][1]["content"]
    assert "[fund:1]" in prompt
    assert "来源=财报快照" in prompt
    assert "日期=2025-09-30" in prompt
    assert event["evidenceReport"]["total"] == 1
    assert event["evidenceReport"]["counts"] == {"FUNDAMENTALS": 1}
    citation = event["citations"]["items"][0]
    assert citation["chunk_uid"] == "fund:1"
    assert citation["source_type"] == "FUNDAMENTALS"
    assert citation["trust_level"] == "FILED"
    assert citation["as_of"] == "2025-09-30"
    assert citation["cited"] is False
    assert event["citations"]["report"]["total"] == 1


async def test_refusal_message_reports_evidence_mix():
    from evidence.bundle import EvidenceBundle, EvidenceItem

    item = EvidenceItem(chunk_uid="web:1", source_type="EXTERNAL_WEB", trust_level="EXTERNAL",
                        title="网页", content="摘要", market="A_SHARE", secid="1.600519",
                        url="https://example.com/x", as_of="2025-12-04")
    bundle = EvidenceBundle(items=(item,), report={
        "total": 1, "counts": {"EXTERNAL_WEB": 1}, "errors": ["tavily:RuntimeError"],
        "skipped": [], "degraded": True,
    })

    async def provider(_task):
        return bundle

    llm = FakeLLM([response("EVIDENCE_INSUFFICIENT")])
    runner = TwoStageValuationRunner(llm, evidence_provider=provider)

    event = await runner.run(TASK)

    assert event["status"] == "FAILED"
    assert event["errorCode"] == "EVIDENCE_INSUFFICIENT"
    assert "网页 1" in event["errorMessage"]
    assert "tavily:RuntimeError" in event["errorMessage"]
    assert event["evidenceReport"]["total"] == 1


async def test_evidence_provider_exception_degrades_to_empty_report():
    async def provider(_task):
        raise RuntimeError("boom")

    llm = FakeLLM([response("EVIDENCE_INSUFFICIENT")])
    runner = TwoStageValuationRunner(llm, evidence_provider=provider)

    event = await runner.run(TASK)

    assert event["status"] == "FAILED"
    assert event["evidenceReport"]["degraded"] is True
    assert "evidence_provider:RuntimeError" in event["evidenceReport"]["errors"]


async def test_stage1_truncated_output_is_not_misreported_as_missing_evidence():
    from core.llm_client import LLMResponse

    llm = FakeLLM([LLMResponse(content="", prompt_tokens=2892, completion_tokens=1500,
                               model="m", finish_reason="length")])
    runner = TwoStageValuationRunner(llm)

    event = await runner.run(TASK)

    assert event["status"] == "FAILED"
    assert event["errorCode"] == "STAGE1_EMPTY"
    assert "finish_reason=length" in event["errorMessage"]


def _scenario_payload(**overrides):
    payload = {
        "company": "宁德时代",
        "currency": "CNY",
        "data_as_of": "2026-09-30",
        "scenarios": [
            {"name": "bear", "value": 200, "probability": 25, "rationale": "a"},
            {"name": "base", "value": 250, "probability": 50, "rationale": "b"},
            {"name": "bull", "value": 320, "probability": 25, "rationale": "c"},
        ],
        "uncertainty": "MEDIUM",
        "citations": [{"chunk_uid": "fund:1", "note": "财报"}],
    }
    payload.update(overrides)
    return payload


def test_parse_stage2_rejects_zero_placeholder_values():
    payload = _scenario_payload()
    for scenario in payload["scenarios"]:
        scenario["value"] = 0.0  # 模型照抄模板

    try:
        parse_stage2_json(json.dumps(payload, ensure_ascii=False))
        raise AssertionError("expected Stage2Error")
    except Exception as exc:
        assert "positive" in str(exc)


def test_parse_stage2_rejects_probability_sum_and_ordering_violations():
    bad_sum = _scenario_payload()
    bad_sum["scenarios"][0]["probability"] = 10  # 10+50+25=85
    try:
        parse_stage2_json(json.dumps(bad_sum, ensure_ascii=False))
        raise AssertionError("expected Stage2Error")
    except Exception as exc:
        assert "sum to 100" in str(exc)

    bad_order = _scenario_payload()
    bad_order["scenarios"][0]["value"] = 400  # bear > base
    try:
        parse_stage2_json(json.dumps(bad_order, ensure_ascii=False))
        raise AssertionError("expected Stage2Error")
    except Exception as exc:
        assert "bear <= base <= bull" in str(exc)


def test_parse_stage2_recomputes_weighted_value_server_side():
    payload = _scenario_payload(weighted_value=1.23)  # 模型算术故意给错

    parsed = parse_stage2_json(json.dumps(payload, ensure_ascii=False))

    # 200*25% + 250*50% + 320*25% = 50 + 125 + 80 = 255
    assert parsed["weighted_value"] == 255.0


def test_parse_stage2_rejects_forbidden_keys():
    invalid = dict(VALID_VALUATION)
    invalid["sell_levels"] = [1, 2, 3]
    try:
        parse_stage2_json(json.dumps(invalid))
        raise AssertionError("expected Stage2Error")
    except Exception as exc:  # Stage2Error
        assert "buy/sell" in str(exc)


async def test_byok_task_runs_on_profile_client_not_site_client():
    from core import security_crypto
    from core.llm_provider import make_task_resolver

    site_llm = FakeLLM([])  # must stay untouched
    byok_llm = FakeLLM([
        response("BYOK Stage1 纪要 [chunk-1]"),
        response(json.dumps(VALID_VALUATION, ensure_ascii=False)),
    ])
    row = {
        "id": 1, "provider_name": "volcano", "api_base": "https://ark.example.com/api/v3",
        "model_name": "deepseek-v4.1-flash",
        "api_key_ciphertext": security_crypto.seal("sk-byok-key"),
        "thinking_enabled": 1, "web_search_enabled": 1, "updated_at": None,
    }

    def loader(user_id):
        assert user_id == 1
        return [row]

    factory = lambda **kwargs: byok_llm  # noqa: E731
    runner = TwoStageValuationRunner(
        site_llm, llm_resolver=make_task_resolver(site_llm, loader=loader, client_factory=factory))

    event = await runner.run({**TASK, "aiSource": "BYOK"})

    assert event["status"] == "SUCCEEDED"
    assert site_llm.calls == []
    assert len(byok_llm.calls) == 2
    assert event["modelUsed"] == "test-model"


async def test_byok_task_without_profile_fails_with_typed_error():
    from core.llm_provider import make_task_resolver

    llm = FakeLLM([])
    runner = TwoStageValuationRunner(
        llm, llm_resolver=make_task_resolver(llm, loader=lambda uid: [], client_factory=lambda **kw: llm))

    event = await runner.run({**TASK, "aiSource": "BYOK"})

    assert event["status"] == "FAILED"
    assert event["errorCode"] == "BYOK_PROFILE_MISSING"
    assert llm.calls == []


async def test_quote_evidence_provider_emits_readonly_scale_anchor():
    from evidence.providers import QuoteEvidenceProvider

    class FakeQuotes:
        async def fetch(self, items):
            assert items == [{"market": "A_SHARE", "secid": "1.600519"}]
            return {"items": [{
                "market": "A_SHARE", "secid": "1.600519", "currency": "CNY",
                "last": "1516.44", "pe": "23.07", "pb": "7.92",
                "asOf": "2026-12-18T15:00:00+08:00", "source": "TENCENT",
            }]}

    outcome = await QuoteEvidenceProvider(FakeQuotes()).gather(TASK)
    assert len(outcome.items) == 1
    item = outcome.items[0]
    assert item.source_type == "QUOTE"
    assert item.as_of == "2026-12-18"
    assert "现价=1516.44" in item.content
    assert "市盈率(PE)=23.07" in item.content
    assert "不得据此给出买卖分档" in item.content


def test_prompts_include_valuation_date_and_anti_bvps_anchor_rule():
    from valuation.prompts import build_stage1_messages, build_stage2_messages

    s1 = build_stage1_messages(TASK, [])
    assert "估值基准日:" in s1[1]["content"]
    assert "严禁机械按 1 倍每股净资产" in s1[0]["content"]
    assert "折算至估值基准日的每股内在价值（现值）" in s1[0]["content"]
    assert "7.5%～9.0%" in s1[0]["content"]
    assert "下行压力参考值" in s1[0]["content"]
    assert "不得仅因缺少第三方一致预期或单季波动就评 HIGH" in s1[0]["content"]

    s1_quick = build_stage1_messages(TASK, [], mode="QUICK")
    assert "快速复核" in s1_quick[0]["content"]
    assert "严禁机械按 1 倍每股净资产" in s1_quick[0]["content"]
    assert "不可执行" in s1_quick[0]["content"]

    s2 = build_stage2_messages("Stage 1 纪要", [])
    assert "估值基准日（data_as_of 填此日期）:" in s2[1]["content"]
    assert "bear < base < bull" in s2[0]["content"]
    assert "bear.high <= base.mid <= bull.low" in s2[0]["content"]


def test_parse_stage2_accepts_banded_scenarios_and_flags_defaults():
    payload = {
        "company": "贵州茅台",
        "currency": "CNY",
        "data_as_of": "2026-12-20",
        "valuation_basis": "present_value",
        "scenarios": [
            {"name": "bear", "low": 1000, "mid": 1150, "high": 1250, "value": 1150, "probability": 25, "method": "PE"},
            {"name": "base", "low": 1350, "mid": 1500, "high": 1650, "value": 1500, "probability": 50, "method": "DCF"},
            {"name": "bull", "low": 1700, "mid": 1850, "high": 2000, "value": 1850, "probability": 25, "method": "PE"},
        ],
        "downside_stress": {"value": 980, "assumptions": "需求继续承压", "thesis_survives": True},
        "uncertainty": "medium",
        "citations": [{"chunk_uid": "fund:1", "note": "年报"}],
    }

    parsed = parse_stage2_json(json.dumps(payload, ensure_ascii=False))
    # 1150*0.25 + 1500*0.50 + 1850*0.25 = 287.5 + 750 + 462.5 = 1500
    assert parsed["weighted_value"] == 1500.0
    assert parsed["uncertainty"] == "MEDIUM"
    assert "default_probabilities" in parsed["quality_flags"]
    assert parsed["scenarios"][0]["value"] == 1150.0


def test_parse_stage2_rejects_invalid_banded_constraints():
    base_payload = {
        "company": "贵州茅台",
        "currency": "CNY",
        "data_as_of": "2026-12-20",
        "scenarios": [
            {"name": "bear", "low": 1000, "mid": 1150, "high": 1250, "probability": 20},
            {"name": "base", "low": 1350, "mid": 1500, "high": 1650, "probability": 55},
            {"name": "bull", "low": 1700, "mid": 1850, "high": 2000, "probability": 25},
        ],
    }

    def _expect_error(mutated, needle):
        try:
            parse_stage2_json(json.dumps(mutated, ensure_ascii=False))
            raise AssertionError(f"expected Stage2Error containing {needle!r}")
        except Exception as exc:
            assert needle in str(exc), f"expected {needle!r} in {exc!r}"

    bad_inner = json.loads(json.dumps(base_payload))
    bad_inner["scenarios"][0]["low"] = 1200  # low > mid
    _expect_error(bad_inner, "low <= mid <= high")

    bad_boundary = json.loads(json.dumps(base_payload))
    bad_boundary["scenarios"][0]["high"] = 1600  # bear.high > base.mid
    _expect_error(bad_boundary, "bear.high <= base.mid <= bull.low")

    bad_value_sync = json.loads(json.dumps(base_payload))
    bad_value_sync["scenarios"][1]["value"] = 1520  # != mid 1500
    _expect_error(bad_value_sync, "value must match mid")

    bad_stress = json.loads(json.dumps(base_payload))
    bad_stress["downside_stress"] = {"value": 1200, "assumptions": "too high"}  # > bear.mid 1150
    _expect_error(bad_stress, "downside_stress value")


def test_parse_stage2_flags_wide_band():
    payload = {
        "company": "示例股",
        "currency": "CNY",
        "data_as_of": "2026-12-20",
        "scenarios": [
            {"name": "bear", "low": 50, "mid": 100, "high": 160, "probability": 30},  # width 1.1 > 1.0
            {"name": "base", "low": 160, "mid": 180, "high": 200, "probability": 45},
            {"name": "bull", "low": 200, "mid": 220, "high": 250, "probability": 25},
        ],
    }
    parsed = parse_stage2_json(json.dumps(payload, ensure_ascii=False))
    assert "range_too_wide" in parsed["quality_flags"]


async def test_stage1_unexecuted_tool_call_is_rejected():
    llm = FakeLLM([response('<tool_call><function=web_search><parameter=query>茅台</parameter></function></tool_call>')])
    runner = TwoStageValuationRunner(llm)

    event = await runner.run(TASK)

    assert event["status"] == "FAILED"
    assert event["errorCode"] == "STAGE1_INCOMPLETE"


async def test_task_worker_passes_cancel_check_to_runner():
    from core.task_worker import TaskWorker

    seen = {}

    class CancelAwareRunner:
        async def run(self, task, cancel_check=None):
            seen["cancel_check"] = cancel_check
            return {**task, "status": "SUCCEEDED"}

    class FakeConsumer:
        async def commit(self):
            seen["committed"] = True

    class FakeProducer:
        async def send_and_wait(self, topic, value=None, key=None):
            seen["produced"] = topic

    async def cancel_fn(_batch_id):
        return False

    worker = TaskWorker(
        CancelAwareRunner(),
        bootstrap_servers="localhost:9092",
        group_id="g",
        dispatch_topic="d",
        event_topic="e",
        dlq_topic="dlq",
        cancel_check=cancel_fn,
        consumer=FakeConsumer(),
        producer=FakeProducer(),
    )
    msg = type("Msg", (), {"value": json.dumps(TASK).encode("utf-8")})()
    await worker.handle_message(msg)
    assert seen["cancel_check"] is cancel_fn
    assert seen["committed"] is True


def test_normalize_stage1_citations_and_enriched_citations_unwrap_chunk_uid():
    evidence = [
        {
            "chunk_uid": "fund:158691908efe373f7138",
            "source_type": "FUNDAMENTALS",
            "trust_level": "FILED",
            "title": "财报快照",
            "content": "2025 归母净利 722.01 亿元",
            "as_of": "2026-12-22",
        },
        {
            "chunk_uid": "quote:0ea0b515d53811852fa6",
            "source_type": "QUOTE",
            "trust_level": "FILED",
            "title": "行情快照",
            "content": "现价 207.76 元",
            "as_of": "2026-12-22",
        },
    ]
    raw = (
        "归母净利 722.01 亿元 [chunk_uid:158691908efe373f7138]，"
        "现价 207.76 元 [chunk_uid:quote:0ea0b515d53811852fa6]，"
        "伪造引用 [chunk_uid:deadbeef1234567890ab]。"
    )
    normalized = normalize_stage1_citations(raw, evidence)
    assert "chunk_uid:" not in normalized
    assert "[fund:158691908efe373f7138]" in normalized
    assert "[quote:0ea0b515d53811852fa6]" in normalized
    assert "deadbeef1234567890ab" not in normalized

    citations = enriched_citations(
        [{"chunk_uid": "chunk_uid:158691908efe373f7138", "note": "年报归母"}],
        evidence,
        {"total": 2},
    )
    items = citations["items"]
    assert len(items) == 2
    assert items[0]["chunk_uid"] == "fund:158691908efe373f7138"
    assert items[0]["cited"] is True
    assert items[0]["note"] == "年报归母"


async def test_runner_normalizes_wrapped_chunk_uid_in_full_report_and_citations():
    evidence_item = {
        "chunk_uid": "fund:158691908efe373f7138",
        "source_type": "FUNDAMENTALS",
        "trust_level": "FILED",
        "title": "财报快照",
        "content": "2025 年归母净利 722.01 亿元",
        "as_of": "2026-12-22",
    }
    stage1_text = "盈利中枢抬升 [chunk_uid:158691908efe373f7138]。"
    stage2_json = json.dumps({
        **VALID_VALUATION,
        "citations": [{"chunk_uid": "chunk_uid:158691908efe373f7138", "note": "年报口径"}],
    }, ensure_ascii=False)
    llm = FakeLLM([response(stage1_text), response(stage2_json)])
    runner = TwoStageValuationRunner(llm)

    event = await runner.run({**TASK, "evidence": [evidence_item]})

    assert event["status"] == "SUCCEEDED"
    assert "chunk_uid:" not in event["fullReportMd"]
    assert "[fund:158691908efe373f7138]" in event["fullReportMd"]
    items = event["citations"]["items"]
    assert len(items) == 1
    assert items[0]["chunk_uid"] == "fund:158691908efe373f7138"
    assert items[0]["cited"] is True
