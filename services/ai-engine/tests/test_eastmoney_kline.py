"""Daily K-line provider: window calculation, strict OHLCV validation, decimal strings."""
from __future__ import annotations

import json
from datetime import date, datetime, timedelta, timezone

import pytest

from providers.eastmoney import (
    EastmoneyKlineProvider,
    build_kline_url,
    ensure_whitelisted,
    parse_kline_payload,
)

SHANGHAI = timezone(timedelta(hours=8))
TODAY = date(2026, 12, 4)


def _payload(*lines: str) -> str:
    return json.dumps({"rc": 0, "data": {"code": "601318", "klines": list(lines)}},
                      ensure_ascii=False)


def test_kline_url_is_whitelisted_and_covers_the_requested_window():
    url = build_kline_url("1.601318", "3y", TODAY)
    assert url.startswith("https://push2his.eastmoney.com/api/qt/stock/kline/get?")
    assert "secid=1.601318" in url
    assert "klt=101" in url and "fqt=1" in url
    assert "beg=20231204" in url
    ensure_whitelisted(url)
    with pytest.raises(ValueError):
        ensure_whitelisted("https://evil.example.com/api/qt/stock/kline/get")


def test_kline_parsing_drops_broken_bars_and_keeps_plain_decimal_strings():
    body = _payload(
        # open, close, high, low, volume, amount, amplitude, changePct, change, turnover
        "2026-12-01,54.10,55.03,55.40,53.90,1234567,6789012345.00,2.76,1.72,0.93,0.51",
        "2026-12-02,55.03,0,55.20,54.80,100,1000.00,0.7,-100.0,-55.03,0.01",
        "2026-12-03,-1,55.00,55.10,54.70,100,1000.00,0.7,0.0,0.0,0.01",
        "not-a-date,55.0,55.1,55.2,54.9,10,100,1,1,0.1,0",
        "2026-12-04,55.00,55.20,40.00,56.00,100,1000.00,0.7,0.0,0.0,0.01",
        "2026-12-05,55.00,55.20,56.00,54.00",
    )
    points = parse_kline_payload(body)

    assert [point["date"] for point in points] == ["2026-12-01"]
    assert points[0]["open"] == "54.10"
    assert points[0]["close"] == "55.03"
    assert points[0]["high"] == "55.40"
    assert points[0]["low"] == "53.90"
    assert points[0]["volume"] == "1234567"
    assert points[0]["changePct"] == "1.72"


def test_kline_parsing_returns_empty_for_broken_payload():
    assert parse_kline_payload("not json") == []
    assert parse_kline_payload(json.dumps({"data": None})) == []


async def test_fetch_returns_points_with_shanghai_as_of():
    provider = EastmoneyKlineProvider(
        clock=lambda: datetime(2026, 12, 4, 10, 15, tzinfo=SHANGHAI))

    async def fake_get(url: str) -> str:
        return _payload("2026-12-03,54.10,55.03,55.40,53.90,1234567,6789012345.00,2.76,1.72,0.93,0.51")

    provider.http_get = fake_get
    result = await provider.fetch("A_SHARE", "1.601318", "1y")

    assert result["market"] == "A_SHARE"
    assert result["currency"] == "CNY"
    assert result["range"] == "1y"
    assert result["source"] == "EASTMONEY"
    assert result["asOf"] == "2026-12-04T10:15:00+08:00"
    assert result["error"] is None
    assert result["points"][0]["close"] == "55.03"


async def test_hk_entity_keeps_its_own_currency_and_never_merges_with_a_share():
    provider = EastmoneyKlineProvider()

    async def fake_get(url: str) -> str:
        assert "secid=116.00700" in url
        return _payload("2026-12-03,335.00,339.60,341.20,333.80,8000000,2700000000.00,2.2,1.35,4.50,0.42")

    provider.http_get = fake_get
    result = await provider.fetch("HK_STOCK", "116.00700", "5y")

    assert result["market"] == "HK_STOCK"
    assert result["secid"] == "116.00700"
    assert result["currency"] == "HKD"
    assert result["points"][0]["close"] == "339.60"


async def test_empty_series_is_reported_not_filled():
    provider = EastmoneyKlineProvider()

    async def fake_get(url: str) -> str:
        return _payload()

    provider.http_get = fake_get
    result = await provider.fetch("A_SHARE", "1.601318", "1y")

    assert result["points"] == []
    assert result["error"] == "kline_unavailable"


async def test_invalid_target_or_range_is_a_caller_error():
    provider = EastmoneyKlineProvider()
    with pytest.raises(ValueError):
        await provider.fetch("A_SHARE", "116.00700", "1y")
    with pytest.raises(ValueError):
        await provider.fetch("A_SHARE", "1.601318", "2y")
