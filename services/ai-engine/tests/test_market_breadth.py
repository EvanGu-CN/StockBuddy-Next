"""Breadth adapter: limit pools, page-level binary search, explicit degradation."""
from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone
from decimal import Decimal

import pytest

from providers import market_breadth
from providers.market_breadth import (
    ERROR_BUDGET,
    ERROR_LIMIT,
    ERROR_SUSPENDED,
    ERROR_UNSORTED,
    EastmoneyBreadthProvider,
    MarketBreadthAggregator,
    TencentBreadthProvider,
    build_clist_url,
    build_pool_url,
    build_tencent_rank_url,
    ensure_breadth_host,
    ensure_tencent_breadth_host,
    parse_clist_payload,
    parse_pool_payload,
    parse_tencent_rank_payload,
    to_trade_date,
    violates_sorted_order,
)
from tests.conftest import post_json

SHANGHAI = timezone(timedelta(hours=8))


def _values(up: int, flat: int, down: int, unknown: int = 0) -> list:
    values: list = [round(10 - index * 0.01, 2) for index in range(up)]
    values += [0] * flat
    values += [round(-0.01 - index * 0.01, 2) for index in range(down)]
    values += ["-"] * unknown
    return values


def _make_get(values: list, *, limit_up: int | None = 37, limit_down: int | None = 57,
              qdate: str = "20261204", fail_pools: bool = False):
    calls: list[str] = []

    async def fake_get(url: str) -> str:
        calls.append(url)
        if "getTopic" in url:
            if fail_pools:
                raise RuntimeError("pool down")
            count = limit_up if "ZTPool" in url else limit_down
            if count is None:
                return json.dumps({"data": None})
            return json.dumps({"data": {"tc": count, "qdate": qdate, "pool": []}})
        page = int(url.split("pn=")[1].split("&")[0])
        chunk = values[(page - 1) * 100: page * 100]
        return json.dumps({"data": {"total": len(values),
                                    "diff": [{"f3": value} for value in chunk]}})

    fake_get.calls = calls  # type: ignore[attr-defined]
    return fake_get


async def _no_sleep(_seconds: float) -> None:
    return None


def _provider(http_get) -> EastmoneyBreadthProvider:
    return EastmoneyBreadthProvider(
        http_get=http_get,
        clock=lambda: datetime(2026, 12, 5, 10, 0, tzinfo=SHANGHAI),
        sleep=_no_sleep,
    )


def test_pool_payload_reads_count_and_trade_date():
    parsed = parse_pool_payload(json.dumps({"data": {"tc": 37, "qdate": 20261204}}))
    assert parsed == {"count": 37, "date": "2026-12-04"}
    assert parse_pool_payload(json.dumps({"data": None})) == {"count": None, "date": None}
    assert parse_pool_payload("not json") == {"count": None, "date": None}


def test_clist_payload_keeps_page_order_for_dict_diffs():
    total, values = parse_clist_payload(json.dumps({
        "data": {"total": 3, "diff": {"0": {"f3": 5.0}, "1": {"f3": 0}, "2": {"f3": "-"}}},
    }))

    assert total == 3
    assert values == [Decimal("5.0"), Decimal("0"), None]


def test_sorted_order_violations_are_detected():
    assert violates_sorted_order([Decimal("3"), Decimal("2"), None]) is False
    assert violates_sorted_order([Decimal("1"), Decimal("2")]) is True
    assert violates_sorted_order([None, Decimal("1")]) is True


def test_only_documented_hosts_are_allowed():
    ensure_breadth_host(build_pool_url("up", to_trade_date("2026-12-04")))
    ensure_breadth_host(build_clist_url(1))
    with pytest.raises(ValueError):
        ensure_breadth_host("https://evil.example.com/api")


def test_trade_date_must_be_iso():
    assert to_trade_date("2026-12-04").isoformat() == "2026-12-04"
    with pytest.raises(ValueError):
        to_trade_date("20261204")


async def test_counts_are_exact_within_the_request_budget():
    values = _values(up=130, flat=5, down=115)
    http_get = _make_get(values)

    result = await _provider(http_get).fetch("2026-12-04")

    assert result["error"] is None
    assert result["total"] == 250
    assert result["up"] == 130
    assert result["flat"] == 5
    assert result["down"] == 115
    assert result["unknown"] == 0
    assert result["limitUp"] == 37
    assert result["limitDown"] == 57
    assert result["tradeDate"] == "2026-12-04"
    assert result["method"] == "PAGE_BINARY_SEARCH"
    page_calls = [url for url in http_get.calls if "clist" in url]
    assert len(page_calls) <= market_breadth.MAX_PAGE_REQUESTS


async def test_suspended_names_never_fold_into_down():
    values = _values(up=130, flat=5, down=110, unknown=5)
    result = await _provider(_make_get(values)).fetch("2026-12-04")

    assert result["error"] == ERROR_SUSPENDED
    assert result["up"] == 130
    assert result["flat"] == 5
    assert result["down"] is None
    assert result["unknown"] is None


async def test_unsorted_page_is_reported_instead_of_counted():
    values = [1.0, 2.0, 3.0] + [0.0] * 5
    result = await _provider(_make_get(values)).fetch("2026-12-04")

    assert result["error"] == ERROR_UNSORTED
    assert result["up"] is None
    assert result["down"] is None


async def test_budget_exhaustion_degrades_explicitly(monkeypatch):
    monkeypatch.setattr(market_breadth, "MAX_PAGE_REQUESTS", 1)
    result = await _provider(_make_get(_values(up=130, flat=5, down=115))).fetch("2026-12-04")

    assert result["error"] == ERROR_BUDGET
    assert result["up"] is None


async def test_limit_pool_outage_keeps_the_counts_and_flags_the_gap():
    result = await _provider(_make_get(_values(up=130, flat=5, down=115), fail_pools=True)).fetch("2026-12-04")

    assert result["error"] == ERROR_LIMIT
    assert result["limitUp"] is None
    assert result["limitDown"] is None
    assert result["up"] == 130


async def test_pool_without_data_for_the_day_is_not_zero():
    result = await _provider(_make_get(_values(up=10, flat=0, down=10), limit_up=None,
                                       limit_down=None)).fetch("2026-12-04")

    assert result["limitUp"] is None
    assert result["limitDown"] is None
    assert result["error"] == ERROR_LIMIT


async def test_clist_outage_degrades_the_whole_count_block():
    async def fake_get(url: str) -> str:
        if "getTopic" in url:
            return json.dumps({"data": {"tc": 37, "qdate": 20261204}})
        raise RuntimeError("throttled")

    result = await _provider(fake_get).fetch("2026-12-04")

    assert result["error"] == "breadth_unavailable"
    assert result["up"] is None
    assert result["limitUp"] == 37


def test_route_rejects_a_malformed_trade_date(client):
    response = post_json(client, "/internal/v1/market/breadth",
                         {"trade_date": "20261204"}, headers={})
    assert response.status_code == 400


def test_route_returns_the_provider_payload(client):
    class _Stub:
        async def fetch(self, trade_date):
            return {"source": "EASTMONEY", "tradeDate": trade_date, "up": 130, "error": None}

    client.app.state.breadth_provider = _Stub()
    response = post_json(client, "/internal/v1/market/breadth",
                         {"trade_date": "2026-12-04"}, headers={})

    assert response.status_code == 200
    assert response.json()["up"] == 130


async def test_tencent_breadth_provider_counts_provable_tail_suspended_and_fails_over():
    ensure_tencent_breadth_host(build_tencent_rank_url(1))
    with pytest.raises(ValueError):
        ensure_tencent_breadth_host("https://evil.example.com/api")

    values = _values(up=130, flat=5, down=110, unknown=4)

    async def qq_get(url: str) -> str:
        if "getTopic" in url:
            count = 46 if "ZTPool" in url else 10
            return json.dumps({"data": {"tc": count, "qdate": "20261218", "pool": []}})
        offset = int(url.split("offset=")[1].split("&")[0])
        chunk = values[offset: offset + 100]
        rank_list = [
            {"zdf": "0.00", "state": "S"} if v is None else {"zdf": str(v), "state": ""}
            for v in chunk
        ]
        return json.dumps({"code": 0, "data": {"total": len(values), "rank_list": rank_list}})

    qq_provider = TencentBreadthProvider(
        http_get=qq_get,
        clock=lambda: datetime(2026, 12, 18, 14, 40, tzinfo=SHANGHAI),
        sleep=_no_sleep,
    )
    res = await qq_provider.fetch("2026-12-18")

    assert res["source"] == "TENCENT"
    assert res["error"] is None
    assert res["total"] == 249
    assert res["up"] == 130
    assert res["flat"] == 5
    assert res["down"] == 110
    assert res["unknown"] == 4
    assert res["limitUp"] == 46
    assert res["limitDown"] == 10

    # If the whole tail page starts with None, exact suspended count is unprovable -> ERROR_SUSPENDED
    many_susp = _values(up=10, flat=0, down=90, unknown=150)

    async def qq_susp_get(url: str) -> str:
        if "getTopic" in url:
            return json.dumps({"data": {"tc": 1, "qdate": "20261218"}})
        offset = int(url.split("offset=")[1].split("&")[0])
        chunk = many_susp[offset: offset + 100]
        rank_list = [
            {"zdf": "0.00", "state": "S"} if v is None else {"zdf": str(v), "state": ""}
            for v in chunk
        ]
        return json.dumps({"code": 0, "data": {"total": len(many_susp), "rank_list": rank_list}})

    susp_res = await TencentBreadthProvider(http_get=qq_susp_get, sleep=_no_sleep).fetch("2026-12-18")
    assert susp_res["error"] == ERROR_SUSPENDED
    assert susp_res["down"] is None

    # Aggregator falls back to Eastmoney when primary fails
    async def broken_qq(_url: str) -> str:
        raise RuntimeError("qq down")

    agg = MarketBreadthAggregator(
        primary=TencentBreadthProvider(http_get=broken_qq, sleep=_no_sleep),
        backup=_provider(_make_get(_values(up=130, flat=5, down=115))),
    )
    fallback_res = await agg.fetch("2026-12-04")
    assert fallback_res["source"] == "EASTMONEY"
    assert fallback_res["up"] == 130
