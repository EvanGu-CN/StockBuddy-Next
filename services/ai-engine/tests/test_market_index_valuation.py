"""csindex daily valuation adapter: structural code check, missing stays None, no percentile here."""
from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone

import pytest

from providers.index_valuation import (
    CsIndexValuationProvider,
    build_perf_url,
    ensure_csindex_host,
    parse_perf_payload,
    to_csindex_code,
)
from tests.conftest import post_json

SHANGHAI = timezone(timedelta(hours=8))


def _row(trade_date: str, close=4082.27, **overrides) -> dict:
    row = {"tradeDate": trade_date, "indexCode": "000300", "close": close,
           "changePct": -0.78, "tradingValue": 5076.22, "peg": 13.3}
    row.update(overrides)
    return row


def _payload(*rows: dict) -> str:
    return json.dumps({"code": "200", "msg": "Success", "data": list(rows)}, ensure_ascii=False)


async def _no_sleep(_seconds: float) -> None:
    return None


def _provider(http_get, clock=None) -> CsIndexValuationProvider:
    return CsIndexValuationProvider(
        http_get=http_get,
        clock=clock or (lambda: datetime(2026, 12, 5, 17, 30, tzinfo=SHANGHAI)),
        sleep=_no_sleep,
    )


def test_index_code_must_be_six_digits():
    assert to_csindex_code("000300") == "000300"
    for rejected in ("1.601318", "HSI", "300", "abcdef", ""):
        with pytest.raises(ValueError):
            to_csindex_code(rejected)


def test_only_the_csindex_host_is_allowed():
    ensure_csindex_host(build_perf_url("000300", datetime(2026, 12, 5).date(),
                                       datetime(2026, 12, 5).date()))
    with pytest.raises(ValueError):
        ensure_csindex_host("https://push2.eastmoney.com/api/qt/ulist.np/get")


def test_payload_is_newest_first_deduped_and_keeps_missing_peg():
    items = parse_perf_payload(_payload(
        _row("20261202"),
        _row("20261204", peg=13.13),
        _row("20261204", peg=99.9),  # duplicate trade date is dropped
        _row("20261203", peg=None),
        _row("bad-date"),
    ))

    assert [item["tradeDate"] for item in items] == ["2026-12-04", "2026-12-03", "2026-12-02"]
    assert items[0]["peg"] == "13.13"
    assert items[1]["peg"] is None  # a missing point stays None, never 0
    assert items[2]["close"] == "4082.27"


async def test_fetch_maps_series_and_clamps_the_window():
    urls: list[str] = []

    async def fake_get(url: str) -> str:
        urls.append(url)
        return _payload(_row("20261204", peg=13.13))

    result = await _provider(fake_get).fetch("000300", years=99)

    assert result["error"] is None
    assert result["source"] == "CSINDEX"
    assert result["indexCode"] == "000300"
    assert result["years"] == 10  # clamped, never an unbounded window
    assert result["items"][0]["peg"] == "13.13"
    assert "indexCode=000300" in urls[0]
    assert "startDate=20161205" in urls[0]


async def test_index_without_a_series_reports_unavailable_instead_of_guessing():
    async def fake_get(_url: str) -> str:
        return _payload()

    result = await _provider(fake_get).fetch("399006")

    assert result["items"] == []
    assert result["error"] == "index_valuation_unavailable"


async def test_upstream_outage_degrades_with_an_empty_series():
    async def fake_get(_url: str) -> str:
        raise RuntimeError("boom")

    result = await _provider(fake_get).fetch("000300")

    assert result["items"] == []
    assert result["error"] == "index_valuation_unavailable"


def test_route_rejects_a_malformed_index_code(client):
    response = post_json(client, "/internal/v1/market/index-valuation",
                         {"index_code": "1.601318", "years": 5}, headers={})
    assert response.status_code == 400


def test_route_returns_the_provider_payload(client):
    class _Stub:
        async def fetch(self, index_code, years):
            return {"source": "CSINDEX", "indexCode": index_code, "years": years,
                    "items": [{"tradeDate": "2026-12-04", "peg": "13.13"}], "error": None}

    client.app.state.index_valuation_provider = _Stub()
    response = post_json(client, "/internal/v1/market/index-valuation",
                         {"index_code": "000300", "years": 5}, headers={})

    assert response.status_code == 200
    assert response.json()["items"][0]["peg"] == "13.13"
