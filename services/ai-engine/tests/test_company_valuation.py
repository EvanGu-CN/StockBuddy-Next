"""Valuation history + FX: whitelist, pagination, missing stays None, HK is explicit."""
from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone

import pytest

from providers.company_valuation import (
    SinaFxProvider,
    EastmoneyValuationHistoryProvider,
    build_history_url,
    ensure_fx_host,
    ensure_valuation_host,
    parse_history_payload,
    parse_sina_fx,
)
from tests.conftest import post_json

SHANGHAI = timezone(timedelta(hours=8))


def _row(trade_date: str, pe=None, pb=None, close=55.0) -> dict:
    return {"TRADE_DATE": trade_date, "PE_TTM": pe, "PB_MRQ": pb, "CLOSE_PRICE": close}


def _history_payload(*rows: dict) -> str:
    return json.dumps({"result": {"pages": 1, "data": list(rows)}}, ensure_ascii=False)


def test_history_url_is_whitelisted_and_filters_server_side():
    url = build_history_url("601318", datetime(2021, 12, 4).date(), 2)
    assert url.startswith("https://datacenter-web.eastmoney.com/api/data/v1/get?")
    assert "RPT_VALUEANALYSIS_DET" in url
    assert "pageSize=500" in url
    assert "sortTypes=-1" in url
    ensure_valuation_host(url)
    with pytest.raises(ValueError):
        ensure_valuation_host("https://evil.example.com/api/data/v1/get")


def test_history_parsing_maps_metrics_and_drops_unusable_rows():
    items = parse_history_payload(_history_payload(
        _row("2026-12-03 00:00:00", 10.19952199, 0.96262832, 55.52),
        _row("2026-12-02 00:00:00", None, 0.9633, 55.56),
        _row("2026-12-01 00:00:00", None, None, 55.0),
        _row("", 9.9, 1.1, 50.0),
    ))

    assert [item["tradeDate"] for item in items] == ["2026-12-03", "2026-12-02"]
    assert items[0]["peTtm"] == "10.19952199"
    assert items[0]["pb"] == "0.96262832"
    assert items[0]["close"] == "55.52"
    # a one-sided row is still usable: PE missing does not invalidate PB
    assert items[1]["peTtm"] is None
    assert items[1]["pb"] == "0.9633"


def test_history_parsing_handles_empty_and_broken_payloads():
    assert parse_history_payload("not json") == []
    assert parse_history_payload(json.dumps({"result": None})) == []


async def test_a_share_fetch_paginates_and_sorts_newest_first():
    provider = EastmoneyValuationHistoryProvider(
        clock=lambda: datetime(2026, 12, 4, 11, 30, tzinfo=SHANGHAI))
    calls: list[str] = []

    async def fake_get(url: str) -> str:
        calls.append(url)
        return _history_payload(
            _row("2026-12-02 00:00:00", 10.2, 0.96),
            _row("2026-12-03 00:00:00", 10.1, 0.95),
        )

    provider.http_get = fake_get
    result = await provider.fetch("A_SHARE", "1.601318", 5)

    assert result["currency"] == "CNY"
    assert result["source"] == "EASTMONEY"
    assert result["years"] == 5
    assert result["error"] is None
    assert [item["tradeDate"] for item in result["items"]] == ["2026-12-03", "2026-12-02"]
    assert len(calls) == 1  # fewer rows than one page -> stop paginating
    assert "TRADE_DATE%3E%3D%272021-12-04%27" in calls[0]


async def test_hk_history_is_explicitly_unavailable_without_any_network_call():
    provider = EastmoneyValuationHistoryProvider()

    async def boom(url: str) -> str:  # pragma: no cover - must never run
        raise AssertionError("HK history must not touch the A-share endpoint")

    provider.http_get = boom
    result = await provider.fetch("HK_STOCK", "116.00700", 5)

    assert result["items"] == []
    assert result["currency"] == "HKD"
    assert result["error"] == "valuation_history_unavailable"


async def test_invalid_target_is_rejected():
    provider = EastmoneyValuationHistoryProvider()
    with pytest.raises(ValueError):
        await provider.fetch("A_SHARE", "116.00700")


def test_sina_fx_parses_the_mid_rate_and_timestamp():
    text = 'var hq_str_HKDCNY="11:30:35,0.8502,0.8509,0.8504,9,0.8503,0.8506,0.8497,0.8502,港元人民币,2026-12-04";'
    parsed = parse_sina_fx(text)

    assert parsed is not None
    assert parsed["rate"] == "0.8503"
    assert parsed["asOf"] == "2026-12-04T11:30:35+08:00"


def test_sina_fx_empty_or_unpriced_feed_is_none():
    assert parse_sina_fx('var hq_str_HKDCNY="";') is None
    assert parse_sina_fx("") is None
    assert parse_sina_fx('var hq_str_HKDCNY="11:30:35,-,-,-,0,-,-,-,-,港元人民币,2026-12-04";') is None


async def test_valuation_history_caches_per_entity_and_fetches_pages_concurrently():
    provider = EastmoneyValuationHistoryProvider(
        clock=lambda: datetime(2026, 12, 4, 11, 30, tzinfo=SHANGHAI),
        cache_ttl_seconds=3600,
    )
    calls: list[str] = []

    async def fake_get(url: str) -> str:
        calls.append(url)
        if "pageNumber=1" in url:
            rows = [_row(f"2026-01-{(i % 28) + 1:02d} 00:00:00", 10.0, 1.0) for i in range(500)]
            # ensure unique trade dates >= 500 by using day offsets
            base = datetime(2025, 1, 1).date()
            rows = [_row((base + timedelta(days=i)).isoformat() + " 00:00:00", 10.0, 1.0) for i in range(500)]
            return json.dumps({"result": {"pages": 3, "data": rows}}, ensure_ascii=False)
        if "pageNumber=2" in url:
            return json.dumps({"result": {"pages": 3, "data": [_row("2024-06-01 00:00:00", 9.0, 0.9)]}}, ensure_ascii=False)
        if "pageNumber=3" in url:
            return json.dumps({"result": {"pages": 3, "data": [_row("2023-06-01 00:00:00", 8.0, 0.8)]}}, ensure_ascii=False)
        return json.dumps({"result": {"pages": 3, "data": []}}, ensure_ascii=False)

    provider.http_get = fake_get
    first = await provider.fetch("A_SHARE", "1.601318", 5)
    assert len(calls) == 3
    assert len(first["items"]) == 502
    assert first["items"][0]["tradeDate"] > first["items"][-1]["tradeDate"]

    # Cache hit: no additional upstream call
    second = await provider.fetch("A_SHARE", "1.601318", 5)
    assert len(calls) == 3
    assert len(second["items"]) == 502

    # Different entity or window misses cache
    await provider.fetch("A_SHARE", "1.600519", 5)
    assert len(calls) == 6
    await provider.fetch("A_SHARE", "1.601318", 3)
    assert len(calls) == 9


async def test_fx_provider_returns_unified_contract():
    provider = SinaFxProvider(clock=lambda: datetime(2026, 12, 4, 11, 31, tzinfo=SHANGHAI))

    async def fake_get(url: str) -> str:
        assert url == "https://hq.sinajs.cn/list=HKDCNY"
        return 'var hq_str_HKDCNY="11:30:35,0.8502,0.8509,0.8504,9,0.8503,0.8506,0.8497,0.8502,港元人民币,2026-12-04";'

    provider.http_get = fake_get
    result = await provider.fetch("HKD", "CNY")

    assert result["base"] == "HKD"
    assert result["quote"] == "CNY"
    assert result["rate"] == "0.8503"
    assert result["asOf"] == "2026-12-04T11:30:35+08:00"
    assert result["error"] is None


async def test_fx_provider_rejects_unknown_pair_and_host():
    provider = SinaFxProvider()
    with pytest.raises(ValueError):
        await provider.fetch("HKD", "USDX")
    with pytest.raises(ValueError):
        ensure_fx_host("https://evil.example.com/list=HKDCNY")


def test_endpoints_require_hmac(client):
    assert client.post("/internal/v1/company/valuation-history",
                       json={"market": "A_SHARE", "secid": "1.601318"}).status_code == 401
    assert client.post("/internal/v1/market/fx", json={"base": "HKD", "quote": "CNY"}).status_code == 401


def test_valuation_history_endpoint_serves_the_provider_contract(client):
    class _StubHistory:
        async def fetch(self, market: str, secid: str, years: int):
            return {"market": market, "secid": secid, "currency": "CNY", "years": years,
                    "source": "EASTMONEY", "fetchedAt": "2026-12-04T11:30:00+08:00",
                    "items": [{"tradeDate": "2026-12-03", "peTtm": "10.1995",
                               "pb": "0.9626", "close": "55.52"}],
                    "error": None}

    client.app.state.valuation_history_provider = _StubHistory()
    response = post_json(client, "/internal/v1/company/valuation-history",
                         {"market": "A_SHARE", "secid": "1.601318", "years": 5}, headers={})

    assert response.status_code == 200
    body = response.json()
    assert body["items"][0]["peTtm"] == "10.1995"
    assert body["years"] == 5


def test_valuation_history_endpoint_rejects_invalid_target(client):
    response = post_json(client, "/internal/v1/company/valuation-history",
                         {"market": "A_SHARE", "secid": "116.00700"}, headers={})
    assert response.status_code == 400


def test_fx_endpoint_serves_the_provider_contract(client):
    class _StubFx:
        async def fetch(self, base: str, quote: str):
            return {"base": base, "quote": quote, "rate": "0.8503",
                    "asOf": "2026-12-04T11:30:35+08:00", "source": "SINA",
                    "fetchedAt": "2026-12-04T11:31:00+08:00", "error": None}

    client.app.state.fx_provider = _StubFx()
    response = post_json(client, "/internal/v1/market/fx", {"base": "HKD", "quote": "CNY"}, headers={})

    assert response.status_code == 200
    assert response.json()["rate"] == "0.8503"


def test_fx_endpoint_rejects_invalid_pair(client):
    response = post_json(client, "/internal/v1/market/fx", {"base": "HKD", "quote": "USDX"}, headers={})
    assert response.status_code == 400
