"""证据层单测：查询计划、四类 provider 的隔离与降级、pipeline 的预算与排序。"""
from __future__ import annotations

import json

import httpx

from evidence.bundle import TRUST_EXTERNAL, TRUST_FILED, TRUST_USER_DOC, EvidenceItem
from evidence.pipeline import EvidencePipeline
from evidence.providers import (AnnouncementEvidenceProvider,
                                FundamentalEvidenceProvider, RagEvidenceProvider,
                                TavilySearchProvider)
from evidence.query_plan import build_query_plan

TASK = {
    "market": "A_SHARE",
    "secid": "1.601318",
    "stockName": "中国平安",
    "userId": 3,
    "valuationMode": "COMPREHENSIVE",
}


class _FakeProvider:
    """Minimal provider stub used to exercise the pipeline budget logic."""

    def __init__(self, name: str, items=None, detail=None, error: Exception | None = None,
                 timeout_seconds: float = 4.0) -> None:
        self.name = name
        self.timeout_seconds = timeout_seconds
        self._items = items or []
        self._detail = detail or {}
        self._error = error

    async def gather(self, task):
        if self._error is not None:
            raise self._error

        class _Outcome:
            def __init__(self, items, detail):
                self.items = items
                self.detail = detail

        return _Outcome(self._items, self._detail)


def _item(uid: str, source: str, trust: str, content: str = "内容", url: str | None = None) -> EvidenceItem:
    return EvidenceItem(chunk_uid=uid, source_type=source, trust_level=trust, title=uid,
                        content=content, market="A_SHARE", secid="1.601318", url=url)


def test_query_plan_scales_with_valuation_mode():
    quick = build_query_plan({**TASK, "valuationMode": "QUICK"})
    full = build_query_plan(TASK)

    assert len(quick) == 2
    assert len(full) == 4
    # 每条查询都必须同时锁住股票名与代码，降低搜到同业/同名公司的概率
    assert all("中国平安" in query and "601318" in query for query in quick)
    assert all("601318" in query for query in full[:3])
    assert build_query_plan(TASK, max_queries=2) == full[:2]


async def test_rag_provider_binds_market_and_secid():
    captured = {}

    class _Retriever:
        def search(self, query, market, secid, top_k=8, user_id=None):
            captured.update(query=query, market=market, secid=secid, top_k=top_k, user_id=user_id)
            return [{"chunk_uid": "chunk-a", "content": "中国平安 2024 年报 营收", "title": "年报"}]

    outcome = await RagEvidenceProvider(_Retriever()).gather(TASK)

    assert captured["market"] == "A_SHARE"
    assert captured["secid"] == "1.601318"
    assert captured["user_id"] == 3
    assert len(outcome.items) == 1
    assert outcome.items[0].trust_level == TRUST_USER_DOC
    assert outcome.items[0].chunk_uid == "chunk-a"


async def test_rag_provider_marks_official_filing_chunks_as_filed():
    class _Retriever:
        def search(self, query, market, secid, top_k=8, user_id=None):
            return [{"chunk_uid": "annual-1", "content": "中国平安 2024 年年报 营业收入",
                     "source_type": "ANNUAL_REPORT", "as_of": "2024-12-31"}]

    outcome = await RagEvidenceProvider(_Retriever()).gather(TASK)

    assert outcome.items[0].trust_level == TRUST_FILED
    assert outcome.items[0].as_of == "2024-12-31"


async def test_fundamentals_provider_keeps_missing_fields_empty():
    class _Fundamentals:
        async def fetch(self, market, secid, limit=None):
            return {
                "currency": "CNY",
                "items": [
                    {"reportDate": "2025-09-30", "reportType": "Q3", "revenue": "100",
                     "netProfit": "10", "roe": None, "eps": "1.2", "bvps": None,
                     "revenueYoy": None, "profitYoy": "5"},
                    {"reportDate": "2025-06-30", "reportType": "H1", "revenue": "90",
                     "netProfit": None, "roe": "8", "eps": None, "bvps": None,
                     "revenueYoy": None, "profitYoy": None},
                ],
            }

    outcome = await FundamentalEvidenceProvider(_Fundamentals()).gather(TASK)

    assert len(outcome.items) == 1
    item = outcome.items[0]
    assert item.trust_level == TRUST_FILED
    assert item.as_of == "2025-09-30"
    latest_line = next(line for line in item.content.split("；") if line.startswith("2025-09-30"))
    assert "ROE" not in latest_line  # 该期缺失的指标不补零、不出现空指标
    assert "营收同比" not in latest_line


async def test_announcement_provider_skips_hk_and_parses_a_share():
    hk = await AnnouncementEvidenceProvider().gather({**TASK, "market": "HK_STOCK", "secid": "116.02318"})
    assert hk.items == []
    assert hk.detail["skipped"] == "unsupported_market"

    async def fake_get(url: str) -> str:
        assert "np-anotice-stock.eastmoney.com" in url
        return json.dumps({"data": {"list": [
            {"title": "关于回购公司股份的公告", "notice_date": "2025-11-20 00:00:00", "art_code": "AN1"},
            {"title": "", "notice_date": "2025-11-19", "art_code": "AN2"},
        ]}}, ensure_ascii=False)

    outcome = await AnnouncementEvidenceProvider(http_get=fake_get).gather(TASK)

    assert len(outcome.items) == 1  # 空标题被丢弃
    assert outcome.items[0].trust_level == TRUST_FILED
    assert outcome.items[0].as_of == "2025-11-20"
    assert "AN1" in (outcome.items[0].url or "")


async def test_tavily_without_key_is_skipped():
    outcome = await TavilySearchProvider("").gather(TASK)

    assert outcome.items == []
    assert outcome.detail["skipped"] == "no_api_key"


async def test_tavily_runs_query_plan_and_dedupes_results():
    seen_queries: list[str] = []

    async def handler(request: httpx.Request) -> httpx.Response:
        payload = json.loads(request.content)
        seen_queries.append(payload["query"])
        assert payload["search_depth"] == "basic"
        return httpx.Response(200, json={"results": [
            {"title": "财报解读", "url": "https://example.com/a?utm=1", "content": "营收增长"},
            {"title": "重复页", "url": "https://example.com/a", "content": "同一篇"},
        ]})

    provider = TavilySearchProvider("tvly-test", transport=httpx.MockTransport(handler))
    outcome = await provider.gather(TASK)

    assert len(seen_queries) == 4
    assert len(outcome.items) == 1  # 去重后仅一条
    assert outcome.items[0].trust_level == TRUST_EXTERNAL
    assert outcome.detail["queriesPlanned"] == 4


async def test_tavily_single_query_failure_does_not_drop_other_evidence():
    async def handler(request: httpx.Request) -> httpx.Response:
        payload = json.loads(request.content)
        if "估值" in payload["query"]:
            return httpx.Response(500, json={"error": "upstream"})
        slug = payload["query"].replace(" ", "-")[:24]
        return httpx.Response(200, json={"results": [
            {"title": "公告", "url": f"https://example.com/{slug}", "content": "分红"},
        ]})

    provider = TavilySearchProvider("tvly-test", transport=httpx.MockTransport(handler))
    outcome = await provider.gather(TASK)

    assert len(outcome.items) == 3  # 4 条查询里 1 条失败，其余 3 条各贡献 1 条
    assert outcome.detail["error"]
    assert any(entry["error"] for entry in outcome.detail["queries"])


async def test_tavily_downgrades_topic_when_unsupported():
    calls = {"count": 0}

    async def handler(request: httpx.Request) -> httpx.Response:
        calls["count"] += 1
        payload = json.loads(request.content)
        if payload.get("topic"):
            return httpx.Response(400, json={"detail": "unsupported topic"})
        return httpx.Response(200, json={"results": [
            {"title": "降级结果", "url": "https://example.com/c", "content": "内容"},
        ]})

    provider = TavilySearchProvider("tvly-test", transport=httpx.MockTransport(handler))
    outcome = await provider.gather({**TASK, "valuationMode": "QUICK"})

    assert len(outcome.items) == 1
    assert outcome.detail.get("degraded") is True
    assert calls["count"] >= 3  # 每条查询先带 topic 失败一次，再不带 topic 重试


async def test_pipeline_caps_web_items_and_orders_filed_facts_first():
    web_items = [_item(f"web-{index}", "EXTERNAL_WEB", TRUST_EXTERNAL,
                       url=f"https://example.com/{index}") for index in range(12)]
    pipeline = EvidencePipeline([
        _FakeProvider("rag", [_item("rag-1", "RAG", TRUST_USER_DOC)]),
        _FakeProvider("fund", [_item("fund-1", "FUNDAMENTALS", TRUST_FILED)]),
        _FakeProvider("tavily", web_items, {"hits": len(web_items)}),
    ], max_items=12, max_web_items=8)

    bundle = await pipeline.gather(TASK)

    assert bundle.report["counts"]["EXTERNAL_WEB"] == 12  # 候选数
    assert bundle.report["returnedCounts"]["EXTERNAL_WEB"] == 8  # 入 prompt 的条数封顶
    assert len(bundle.items) == 10
    assert bundle.items[0].trust_level == TRUST_FILED
    assert bundle.items[1].trust_level == TRUST_USER_DOC
    assert bundle.items[-1].trust_level == TRUST_EXTERNAL


async def test_pipeline_records_provider_failure_as_degraded():
    pipeline = EvidencePipeline([
        _FakeProvider("fund", [_item("fund-1", "FUNDAMENTALS", TRUST_FILED)]),
        _FakeProvider("tavily", error=RuntimeError("boom")),
    ])

    bundle = await pipeline.gather(TASK)

    assert [item.chunk_uid for item in bundle.items] == ["fund-1"]
    assert bundle.report["degraded"] is True
    assert "tavily:RuntimeError" in bundle.report["errors"]


async def test_pipeline_marks_missing_provider_configuration():
    pipeline = EvidencePipeline([
        _FakeProvider("tavily", [], {"skipped": "no_api_key"}),
    ])

    bundle = await pipeline.gather(TASK)

    assert bundle.report["total"] == 0
    assert bundle.report["skipped"] == ["tavily:no_api_key"]
    assert bundle.is_empty()


async def test_pipeline_reports_per_provider_hits_failures_and_latency():
    """O-02：拒答面板要能逐 provider 说明「命中几条 / 为什么没命中 / 花了多久」。"""
    pipeline = EvidencePipeline([
        _FakeProvider("rag", [_item("rag-1", "RAG", TRUST_USER_DOC)], {"hits": 1}),
        _FakeProvider("fundamentals", [_item("fund-1", "FUNDAMENTALS", TRUST_FILED)], {"hits": 1}),
        _FakeProvider("announcement", error=RuntimeError("boom")),
        _FakeProvider("tavily", [], {"skipped": "no_api_key"}),
    ])

    bundle = await pipeline.gather(TASK)
    providers = bundle.report["providers"]

    assert providers["rag"]["items"] == 1
    assert providers["rag"]["elapsedMs"] >= 0
    assert providers["fundamentals"]["items"] == 1
    assert providers["announcement"]["error"] == "RuntimeError"
    assert providers["announcement"]["items"] == 0
    assert providers["announcement"]["elapsedMs"] >= 0
    assert providers["tavily"]["items"] == 0
    assert providers["tavily"]["skipped"] == "no_api_key"
    assert "announcement:RuntimeError" in bundle.report["errors"]
    assert bundle.report["degraded"] is True


async def test_fundamentals_provider_distinguishes_hk_report_and_trading_currency():
    seen = {}

    class _HkFundamentals:
        async def fetch(self, market, secid, limit=None):
            seen["limit"] = limit
            return {
                "currency": "HKD",
                "items": [{
                    "reportDate": "2025-12-31",
                    "reportType": "ANNUAL",
                    "currency": "CNY",
                    "revenue": "751766000000",
                    "netProfit": "224842000000",
                    "eps": "24.75",
                    "roe": "21.13",
                }],
            }

    hk_task = {"market": "HK_STOCK", "secid": "116.00700", "stockName": "腾讯控股"}
    outcome = await FundamentalEvidenceProvider(_HkFundamentals()).gather(hk_task)

    assert seen["limit"] == 8
    assert len(outcome.items) == 1
    content = outcome.items[0].content
    assert "财报披露币种=CNY" in content
    assert "交易币种=HKD" in content
    assert "按汇率折算为HKD" in content


async def test_fx_evidence_provider_fetches_hk_and_skips_a_share():
    from evidence.providers import FxEvidenceProvider

    class _FakeFx:
        async def fetch(self, base="HKD", quote="CNY"):
            assert (base, quote) == ("HKD", "CNY")
            return {"base": "HKD", "quote": "CNY", "rate": "0.9200", "asOf": "2026-12-20T15:00:00+08:00", "source": "SINA"}

    a_outcome = await FxEvidenceProvider(_FakeFx()).gather(TASK)
    assert a_outcome.items == []
    assert a_outcome.detail["skipped"] == "not_needed_for_a_share"

    hk_task = {"market": "HK_STOCK", "secid": "116.00700", "stockName": "腾讯控股"}
    hk_outcome = await FxEvidenceProvider(_FakeFx()).gather(hk_task)
    assert len(hk_outcome.items) == 1
    item = hk_outcome.items[0]
    assert item.source_type == "FX"
    assert item.trust_level == TRUST_FILED
    assert "1 HKD = 0.9200 CNY" in item.content
    assert "1 CNY ≈ 1.0870 HKD" in item.content
