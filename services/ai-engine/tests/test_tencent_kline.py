"""Tencent K-line fallback: symbol mapping, strict OHLCV validation and failover."""
from __future__ import annotations

import json
from datetime import date, datetime, timedelta, timezone

import pytest

from providers.tencent_kline import (
    KlineAggregator,
    TencentKlineProvider,
    build_kline_url,
    ensure_whitelisted,
    parse_kline_payload,
)

SHANGHAI = timezone(timedelta(hours=8))


def _payload(symbol: str, key: str, rows: list[list[object]]) -> str:
    return json.dumps({"code": 0, "msg": "", "data": {symbol: {key: rows}}}, ensure_ascii=False)


def test_kline_url_is_whitelisted_and_carries_forward_adjustment():
    url = build_kline_url("hk00700", "3y")
    assert url.startswith("https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?")
    assert "param=hk00700%2Cday%2C%2C%2C900%2Cqfq" in url
    ensure_whitelisted(url)
    with pytest.raises(ValueError):
        ensure_whitelisted("https://evil.example.com/appstock/app/fqkline/get")
    with pytest.raises(ValueError):
        build_kline_url("hk00700", "2y")


def test_hk_rows_are_parsed_and_broken_bars_dropped():
    body = _payload("hk00700", "day", [
        ["2026-12-01", "589.000", "590.500", "594.500", "585.500", "15952765.000", {"cqr": "x"}],
        ["2026-12-02", "590.500", "0", "592.000", "588.000", "100"],
        ["2026-12-03", "-1", "590.000", "592.000", "588.000", "100"],
        ["2026-12-04", "590.000", "591.000", "580.000", "592.000", "100"],
        ["not-a-date", "590.000", "591.000", "592.000", "588.000", "100"],
        ["2026-12-05", "590.000", "591.000", "592.000"],
    ])
    points = parse_kline_payload(body, "hk00700", date(2026, 1, 1))

    assert [point["date"] for point in points] == ["2026-12-01"]
    assert points[0]["open"] == "589"
    assert points[0]["close"] == "590.5"
    assert points[0]["high"] == "594.5"
    assert points[0]["low"] == "585.5"
    assert points[0]["volume"] == "15952765"
    # Tencent 不返回成交额与涨跌幅：保持 None，不估算
    assert points[0]["amount"] is None
    assert points[0]["changePct"] is None


def test_a_share_rows_come_from_qfqday_and_respect_the_window_start():
    body = _payload("sh600519", "qfqday", [
        ["2026-12-01", "1371.519", "1393.019", "1400.009", "1371.019", "47159.000"],
        ["2025-11-28", "1300.000", "1310.000", "1320.000", "1290.000", "40000.000"],
    ])
    points = parse_kline_payload(body, "sh600519", date(2025, 12, 4))
    assert [point["date"] for point in points] == ["2026-12-01"]


def test_broken_payload_is_empty():
    assert parse_kline_payload("not json", "hk00700") == []
    assert parse_kline_payload(json.dumps({"data": None}), "hk00700") == []
    assert parse_kline_payload(json.dumps({"data": {"hk00700": {"day": "oops"}}}), "hk00700") == []


async def test_fetch_reports_tencent_source_and_shanghai_as_of():
    provider = TencentKlineProvider(
        clock=lambda: datetime(2026, 12, 4, 10, 15, tzinfo=SHANGHAI))

    async def fake_get(url: str) -> str:
        assert "hk00700" in url
        return _payload("hk00700", "day", [
            ["2026-12-03", "589.000", "590.500", "594.500", "585.500", "15952765.000"],
        ])

    provider.http_get = fake_get
    result = await provider.fetch("HK_STOCK", "116.00700", "1y")

    assert result["market"] == "HK_STOCK"
    assert result["currency"] == "HKD"
    assert result["source"] == "TENCENT"
    assert result["asOf"] == "2026-12-04T10:15:00+08:00"
    assert result["error"] is None
    assert result["points"][0]["close"] == "590.5"


class _StubProvider:
    def __init__(self, result: dict | None = None, error: Exception | None = None) -> None:
        self._result = result
        self._error = error
        self.calls = 0

    async def fetch(self, market: str, secid: str, range_key: str = "1y") -> dict:
        self.calls += 1
        if self._error is not None:
            raise self._error
        return self._result


def _series(source: str, points: list[dict]) -> dict:
    return {
        "market": "A_SHARE", "secid": "1.600519", "currency": "CNY", "range": "1y",
        "source": source, "asOf": "2026-12-04T10:15:00+08:00", "points": points,
        "error": None if points else "kline_unavailable",
    }


async def test_aggregator_falls_back_when_primary_raises():
    primary = _StubProvider(error=RuntimeError("server disconnected"))
    backup = _StubProvider(result=_series("TENCENT", [{"date": "2026-12-03", "close": "590.5"}]))
    aggregator = KlineAggregator(primary=primary, backup=backup)

    result = await aggregator.fetch("A_SHARE", "1.600519", "1y")
    assert result["source"] == "TENCENT"
    assert primary.calls == 1 and backup.calls == 1


async def test_aggregator_falls_back_when_primary_returns_no_points():
    primary = _StubProvider(result=_series("EASTMONEY", []))
    backup = _StubProvider(result=_series("TENCENT", [{"date": "2026-12-03", "close": "590.5"}]))
    aggregator = KlineAggregator(primary=primary, backup=backup)

    result = await aggregator.fetch("A_SHARE", "1.600519", "1y")
    assert result["source"] == "TENCENT"


async def test_aggregator_returns_empty_backup_when_both_sources_have_no_bars():
    primary = _StubProvider(result=_series("EASTMONEY", []))
    backup = _StubProvider(result=_series("TENCENT", []))
    aggregator = KlineAggregator(primary=primary, backup=backup)

    result = await aggregator.fetch("A_SHARE", "1.600519", "1y")
    assert result["points"] == []
    assert result["error"] == "kline_unavailable"


async def test_aggregator_raises_primary_error_when_both_sources_fail():
    primary = _StubProvider(error=RuntimeError("eastmoney down"))
    backup = _StubProvider(error=RuntimeError("tencent down"))
    aggregator = KlineAggregator(primary=primary, backup=backup)

    with pytest.raises(RuntimeError, match="eastmoney down"):
        await aggregator.fetch("A_SHARE", "1.600519", "1y")
