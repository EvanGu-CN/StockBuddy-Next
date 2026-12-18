"""Index snapshot adapter: whitelist, decimal strings, missing stays None, bounded retry."""
from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone

import pytest

from providers.market_indices import (
    INDEX_WHITELIST,
    EastmoneyIndexProvider,
    build_index_url,
    ensure_index_host,
    parse_index_payload,
    to_index_code,
)
from tests.conftest import post_json

SHANGHAI = timezone(timedelta(hours=8))


def _row(code: str, market_id: int, name: str, **overrides) -> dict:
    row = {
        "f2": 3618.69, "f3": -1.24, "f4": -45.33, "f6": 934160268199.5,
        "f12": code, "f13": market_id, "f14": name,
        "f15": 3685.62, "f16": 3607.62, "f17": 3685.62, "f18": 3664.02,
        "f124": 1796371917,
    }
    row.update(overrides)
    return row


def _payload(*rows: dict) -> str:
    return json.dumps({"data": {"diff": list(rows)}}, ensure_ascii=False)


async def _no_sleep(_seconds: float) -> None:
    return None


def _provider(http_get, clock=None) -> EastmoneyIndexProvider:
    return EastmoneyIndexProvider(
        http_get=http_get,
        clock=clock or (lambda: datetime(2026, 12, 5, 10, 0, tzinfo=SHANGHAI)),
        sleep=_no_sleep,
    )


def test_index_code_whitelist_never_accepts_a_stock_secid():
    assert to_index_code("000001") == "000001"
    assert to_index_code("hsi") == "HSI"
    for rejected in ("1.601318", "116.02318", "600519", "", "SPX500"):
        with pytest.raises(ValueError):
            to_index_code(rejected)


def test_only_the_documented_host_is_allowed():
    ensure_index_host(build_index_url(["1.000001"]))
    with pytest.raises(ValueError):
        ensure_index_host("https://push2his.eastmoney.com/api/qt/stock/kline/get")


def test_payload_keeps_decimals_and_epoch_timestamp():
    rows = parse_index_payload(_payload(_row("000001", 1, "上证指数"), _row("HSI", 100, "恒生指数")))

    assert set(rows) == {"1.000001", "100.HSI"}
    assert rows["1.000001"]["last"] == 3618.69
    assert rows["100.HSI"]["epoch"] == 1796371917


async def test_fetch_returns_decimal_strings_and_index_as_of():
    calls: list[str] = []

    async def fake_get(url: str) -> str:
        calls.append(url)
        return _payload(_row("000001", 1, "上证指数"), _row("HSI", 100, "恒生指数"))

    result = await _provider(fake_get).fetch(["000001", "HSI"])

    assert result["error"] is None
    assert result["source"] == "EASTMONEY"
    items = {item["code"]: item for item in result["items"]}
    assert items["000001"]["last"] == "3618.69"
    assert items["000001"]["changePct"] == "-1.24"
    assert items["000001"]["turnover"] == "934160268199.5"
    assert items["000001"]["region"] == "CN"
    assert items["HSI"]["region"] == "HK"
    assert items["HSI"]["currency"] == "HKD"
    assert items["000001"]["asOf"] == "2026-12-04T16:11:57+08:00"
    assert result["asOf"] == "2026-12-04T16:11:57+08:00"
    # the request carries eastmoney index ids, never a stock secid
    assert "secids=1.000001%2C100.HSI" in calls[0] or "secids=1.000001,100.HSI" in calls[0]


async def test_missing_index_stays_null_instead_of_zero():
    async def fake_get(_url: str) -> str:
        return _payload(_row("000001", 1, "上证指数"))

    result = await _provider(fake_get).fetch(["000001", "000300"])

    items = {item["code"]: item for item in result["items"]}
    assert items["000300"]["last"] is None
    assert items["000300"]["changePct"] is None
    assert items["000300"]["error"] == "index_quote_not_found"
    assert items["000001"]["error"] is None


async def test_upstream_outage_degrades_after_one_bounded_retry():
    calls: list[str] = []

    async def fake_get(url: str) -> str:
        calls.append(url)
        raise RuntimeError("boom")

    result = await _provider(fake_get).fetch(["000001"])

    assert len(calls) == 2  # two attempts, never an unbounded retry loop
    assert result["error"] == "index_quote_unavailable"
    assert result["items"][0]["last"] is None
    assert result["items"][0]["error"] == "index_quote_not_found"


async def test_second_attempt_can_succeed():
    state = {"calls": 0}

    async def fake_get(_url: str) -> str:
        state["calls"] += 1
        if state["calls"] == 1:
            raise RuntimeError("throttled")
        return _payload(_row("000001", 1, "上证指数"))

    result = await _provider(fake_get).fetch(["000001"])

    assert state["calls"] == 2
    assert result["error"] is None
    assert result["items"][0]["last"] == "3618.69"


def test_default_request_covers_the_whole_whitelist():
    async def fake_get(url: str) -> str:
        assert all(meta["emSecid"] in url for meta in INDEX_WHITELIST.values())
        return _payload()

    import asyncio

    result = asyncio.run(_provider(fake_get).fetch())
    assert len(result["items"]) == len(INDEX_WHITELIST)


def test_route_requires_hmac(client):
    response = client.post("/internal/v1/market/indices", json={"codes": ["000001"]})
    assert response.status_code == 401


def test_route_rejects_a_code_outside_the_whitelist(client):
    response = post_json(client, "/internal/v1/market/indices",
                         {"codes": ["1.601318"]}, headers={})
    assert response.status_code == 400


def test_route_returns_the_provider_payload(client):
    class _Stub:
        async def fetch(self, codes):
            return {"source": "EASTMONEY", "fetchedAt": "2026-12-05T10:00:00+08:00",
                    "asOf": None, "items": [{"code": codes[0], "last": "3618.69"}], "error": None}

    client.app.state.index_provider = _Stub()
    response = post_json(client, "/internal/v1/market/indices",
                         {"codes": ["000001"]}, headers={})

    assert response.status_code == 200
    assert response.json()["items"][0]["code"] == "000001"
