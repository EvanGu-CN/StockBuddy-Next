"""Keyword symbol lookup: A/H stay separate, ETF/funds/bonds/US are filtered out."""
from __future__ import annotations

import json

import pytest

from providers.eastmoney import EastmoneyResolveProvider, build_suggest_url, parse_suggest_payload
from tests.conftest import post_json


def _row(code: str, market_num: str, name: str, type_name: str) -> dict:
    return {
        "Code": code,
        "Name": name,
        "MktNum": market_num,
        "SecurityTypeName": type_name,
        "QuoteID": f"{market_num}.{code}",
    }


def _payload(*rows: dict) -> str:
    return json.dumps({"QuotationCodeTable": {"Data": list(rows)}}, ensure_ascii=False)


def test_suggest_url_targets_the_whitelisted_search_host():
    url = build_suggest_url("中国平安", 10)
    assert url.startswith("https://searchapi.eastmoney.com/api/suggest/get?")
    assert "type=14" in url
    assert "count=20" in url


def test_same_company_resolves_into_independent_a_and_h_candidates():
    body = _payload(
        _row("601318", "1", "中国平安", "沪A"),
        _row("02318", "116", "中国平安", "港股"),
    )
    items = parse_suggest_payload(body)

    assert [(item["market"], item["secid"]) for item in items] == [
        ("A_SHARE", "1.601318"),
        ("HK_STOCK", "116.02318"),
    ]
    assert [item["currency"] for item in items] == ["CNY", "HKD"]
    assert items[1]["board"] == "港股"


def test_etf_bond_fund_and_us_listings_are_removed():
    body = _payload(
        _row("601318", "1", "中国平安", "沪A"),
        _row("510300", "1", "沪深300ETF", "ETF"),
        _row("113050", "1", "招路转债", "可转债"),
        _row("000001", "0", "华夏成长混合", "基金"),
        _row("AAPL", "105", "苹果", "美股"),
        _row("00700", "116", "腾讯控股", "港股"),
    )
    items = parse_suggest_payload(body)

    assert [(item["market"], item["secid"]) for item in items] == [
        ("A_SHARE", "1.601318"),
        ("HK_STOCK", "116.00700"),
    ]


def test_hk_rmb_counter_is_dropped_so_hkd_stays_the_only_currency():
    body = _payload(
        _row("02318", "116", "中国平安", "港股"),
        _row("82318", "116", "中国平安-R", "港股"),
    )
    items = parse_suggest_payload(body)

    assert [(item["market"], item["secid"], item["currency"]) for item in items] == [
        ("HK_STOCK", "116.02318", "HKD"),
    ]


def test_duplicates_are_collapsed_and_limit_is_respected():
    body = _payload(
        _row("601318", "1", "中国平安", "沪A"),
        _row("601318", "1", "中国平安", "沪A"),
        _row("02318", "116", "中国平安", "港股"),
        _row("600036", "1", "招商银行", "沪A"),
    )
    assert len(parse_suggest_payload(body)) == 3
    assert [item["secid"] for item in parse_suggest_payload(body, limit=2)] == ["1.601318", "116.02318"]


def test_unknown_shape_payload_is_empty():
    assert parse_suggest_payload("not json") == []
    assert parse_suggest_payload(json.dumps({"QuotationCodeTable": None})) == []


async def test_provider_returns_nothing_for_blank_keyword():
    provider = EastmoneyResolveProvider()
    assert await provider.search("   ") == []


def test_endpoint_requires_hmac(client):
    response = client.post("/internal/v1/stocks/resolve", json={"query": "中国平安"})
    assert response.status_code == 401


def test_endpoint_returns_a_and_h_candidates(client):
    class _StubResolver:
        def __init__(self) -> None:
            self.calls: list[tuple[str, int]] = []

        async def search(self, keyword: str, limit: int):
            self.calls.append((keyword, limit))
            return parse_suggest_payload(_payload(
                _row("601318", "1", "中国平安", "沪A"),
                _row("02318", "116", "中国平安", "港股"),
            ), limit)

    stub = _StubResolver()
    client.app.state.stock_resolver = stub

    response = post_json(client, "/internal/v1/stocks/resolve",
                         {"query": " 中国平安 ", "limit": 10}, headers={})

    assert response.status_code == 200
    body = response.json()
    assert body["query"] == "中国平安"
    assert [item["secid"] for item in body["items"]] == ["1.601318", "116.02318"]
    assert stub.calls == [("中国平安", 10)]


def test_endpoint_rejects_blank_query(client):
    response = post_json(client, "/internal/v1/stocks/resolve", {"query": "  "}, headers={})
    assert response.status_code == 400


def test_kline_endpoint_requires_hmac_and_validates_target(client):
    assert client.post("/internal/v1/quotes/kline",
                       json={"market": "A_SHARE", "secid": "1.601318"}).status_code == 401

    bad_range = post_json(client, "/internal/v1/quotes/kline",
                          {"market": "A_SHARE", "secid": "1.601318", "range": "2y"}, headers={})
    assert bad_range.status_code == 400

    bad_market = post_json(client, "/internal/v1/quotes/kline",
                           {"market": "A_SHARE", "secid": "116.00700"}, headers={})
    assert bad_market.status_code == 400


def test_kline_endpoint_serves_the_provider_contract(client):
    class _StubKline:
        async def fetch(self, market: str, secid: str, range_key: str):
            return {"market": market, "secid": secid, "currency": "CNY", "range": range_key,
                    "source": "EASTMONEY", "asOf": "2026-12-04T10:15:00+08:00",
                    "points": [{"date": "2026-12-03", "open": "54.10", "close": "55.03",
                                "high": "55.40", "low": "53.90", "volume": "1234567",
                                "amount": "6789012345.00", "changePct": "1.72"}],
                    "error": None}

    client.app.state.kline_provider = _StubKline()

    response = post_json(client, "/internal/v1/quotes/kline",
                         {"market": "A_SHARE", "secid": "1.601318", "range": "1Y"}, headers={})

    assert response.status_code == 200
    body = response.json()
    assert body["range"] == "1y"
    assert body["points"][0]["close"] == "55.03"
    assert body["error"] is None


@pytest.mark.parametrize("keyword", ["", "   "])
async def test_provider_rejects_blank_keyword_without_network(keyword):
    provider = EastmoneyResolveProvider()

    async def boom(url: str) -> str:  # pragma: no cover - must never run
        raise AssertionError("network must not be touched for a blank keyword")

    provider.http_get = boom
    assert await provider.search(keyword) == []
