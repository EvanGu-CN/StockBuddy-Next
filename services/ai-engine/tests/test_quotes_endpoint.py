"""HTTP contract of POST /internal/v1/quotes/batch (Java QuoteService consumer)."""
from __future__ import annotations

from tests.conftest import post_json


class _StubAggregator:
    def __init__(self, payload: dict):
        self.payload = payload
        self.calls: list[list[dict]] = []

    async def fetch(self, items):
        self.calls.append(list(items))
        return self.payload


def _unified(market: str, secid: str, last: str | None, currency: str, source: str | None) -> dict:
    return {
        "market": market,
        "secid": secid,
        "currency": currency,
        "name": "中国平安",
        "last": last,
        "prevClose": "54.36",
        "change": "0.67",
        "changePct": "1.23",
        "open": "54.50",
        "high": "55.80",
        "low": "54.10",
        "pe": "9.80",
        "pb": "1.05",
        "marketCap": "1050000000000",
        "floatMarketCap": None,
        "dividendYield": None,
        "turnoverRate": "0.42",
        "source": source,
        "stale": False,
        "asOf": "2026-12-04T10:15:00+08:00",
        "error": None if last else "quote_unavailable",
    }


def test_batch_requires_hmac(client):
    response = client.post("/internal/v1/quotes/batch",
                           json={"items": [{"market": "A_SHARE", "secid": "1.601318"}]})
    assert response.status_code == 401


def test_batch_returns_unified_dto_with_null_not_zero(client):
    aggregator = _StubAggregator({
        "items": [_unified("A_SHARE", "1.601318", None, "CNY", None)],
        "sourceHealth": "DOWN",
        "asOf": "2026-12-04T10:15:00+08:00",
    })
    client.app.state.quote_aggregator = aggregator

    response = post_json(
        client,
        "/internal/v1/quotes/batch",
        {"items": [{"market": "A_SHARE", "secid": "1.601318"}]},
        headers={},
    )

    assert response.status_code == 200
    body = response.json()
    assert body["sourceHealth"] == "DOWN"
    item = body["items"][0]
    assert item["last"] is None
    assert item["dividendYield"] is None
    assert item["error"] == "quote_unavailable"
    assert aggregator.calls == [[{"market": "A_SHARE", "secid": "1.601318"}]]


def test_batch_passes_a_and_h_targets_through_separately(client):
    aggregator = _StubAggregator({
        "items": [
            _unified("A_SHARE", "1.601318", "55.03", "CNY", "TENCENT"),
            _unified("HK_STOCK", "116.00700", "339.60", "HKD", "TENCENT"),
        ],
        "sourceHealth": "OK",
        "asOf": "2026-12-04T10:15:00+08:00",
    })
    client.app.state.quote_aggregator = aggregator

    response = post_json(
        client,
        "/internal/v1/quotes/batch",
        {"items": [
            {"market": "A_SHARE", "secid": "1.601318"},
            {"market": "HK_STOCK", "secid": "116.00700"},
        ]},
        headers={},
    )

    assert response.status_code == 200
    payload = response.json()
    assert [i["secid"] for i in payload["items"]] == ["1.601318", "116.00700"]
    assert payload["items"][0]["currency"] == "CNY"
    assert payload["items"][1]["currency"] == "HKD"
    # numbers are decimal strings so the Java side can use BigDecimal
    assert payload["items"][0]["last"] == "55.03"
