"""Industry board adapter: board-only rows, three sorted requests, partial degradation."""
from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone

import pytest

from providers.market_sectors import (
    KIND_GAINER,
    KIND_INFLOW,
    KIND_LOSER,
    EastmoneySectorProvider,
    MarketSectorAggregator,
    SinaSectorProvider,
    build_sector_url,
    build_sina_sector_url,
    ensure_sector_host,
    ensure_sina_sector_host,
    parse_sector_payload,
    parse_sina_sector_payload,
    to_top,
)
from tests.conftest import post_json

SHANGHAI = timezone(timedelta(hours=8))


def _row(code: str, name: str, change_pct=2.13, market_id=90, **overrides) -> dict:
    row = {"f2": 4435.85, "f3": change_pct, "f12": code, "f13": market_id,
           "f14": name, "f20": 2762712704000, "f62": 926318928.0}
    row.update(overrides)
    return row


def _payload(*rows: dict) -> str:
    return json.dumps({"data": {"total": len(rows), "diff": list(rows)}}, ensure_ascii=False)


async def _no_sleep(_seconds: float) -> None:
    return None


def _provider(http_get) -> EastmoneySectorProvider:
    return EastmoneySectorProvider(
        http_get=http_get,
        clock=lambda: datetime(2026, 12, 5, 10, 0, tzinfo=SHANGHAI),
        sleep=_no_sleep,
    )


def test_only_board_rows_are_accepted():
    items = parse_sector_payload(_payload(
        _row("BK1575", "白酒Ⅲ"),
        _row("600519", "贵州茅台", market_id=1),  # a stock row must never leak in
        _row("BK1277", ""),
    ), KIND_GAINER)

    assert [item["code"] for item in items] == ["BK1575"]
    assert items[0]["kind"] == KIND_GAINER
    assert items[0]["rank"] == 1
    assert items[0]["changePct"] == "2.13"
    assert items[0]["mainNetInflow"] == "926318928.0"


def test_missing_numbers_stay_none():
    items = parse_sector_payload(_payload(_row("BK1575", "白酒Ⅲ", f20=None, f62="-")), KIND_LOSER)

    assert items[0]["marketCap"] is None
    assert items[0]["mainNetInflow"] is None


def test_top_is_clamped():
    assert to_top(None) == 10
    assert to_top(0) == 1
    assert to_top(999) == 20


def test_only_the_documented_host_is_allowed():
    ensure_sector_host(build_sector_url(KIND_GAINER, 10))
    with pytest.raises(ValueError):
        ensure_sector_host("https://push2ex.eastmoney.com/getTopicZTPool")


async def test_three_sorted_requests_produce_three_kinds():
    urls: list[str] = []

    async def fake_get(url: str) -> str:
        urls.append(url)
        kind = KIND_LOSER if "po=0" in url else (KIND_INFLOW if "fid=f62" in url else KIND_GAINER)
        return _payload(_row("BK1575", f"板块-{kind}"))

    result = await _provider(fake_get).fetch(5)

    assert result["error"] is None
    assert [item["kind"] for item in result["items"]] == [KIND_GAINER, KIND_LOSER, KIND_INFLOW]
    assert len(urls) == 3
    assert all("pz=5" in url for url in urls)


async def test_one_failing_board_list_is_flagged_as_partial():
    async def fake_get(url: str) -> str:
        if "po=0" in url:
            raise RuntimeError("throttled")
        return _payload(_row("BK1575", "白酒Ⅲ"))

    result = await _provider(fake_get).fetch(5)

    assert result["error"] == "sector_partial"
    assert [item["kind"] for item in result["items"]] == [KIND_GAINER, KIND_INFLOW]


async def test_total_outage_returns_no_items_instead_of_guesses():
    async def fake_get(_url: str) -> str:
        raise RuntimeError("down")

    result = await _provider(fake_get).fetch(5)

    assert result["items"] == []
    assert result["error"] == "sector_unavailable"


def test_route_returns_the_provider_payload(client):
    class _Stub:
        async def fetch(self, top):
            return {"source": "EASTMONEY", "items": [{"code": "BK1575", "rank": 1}],
                    "error": None, "top": top}

    client.app.state.sector_provider = _Stub()
    response = post_json(client, "/internal/v1/market/sectors", {"top": 5}, headers={})

    assert response.status_code == 200
    assert response.json()["items"][0]["code"] == "BK1575"


def test_route_requires_hmac(client):
    response = client.post("/internal/v1/market/sectors", json={"top": 5})
    assert response.status_code == 401


async def test_sina_sector_provider_parses_decimal_pct_and_fails_over():
    ensure_sina_sector_host(build_sina_sector_url(KIND_GAINER, 10))
    with pytest.raises(ValueError):
        ensure_sina_sector_host("https://evil.example.com/api")

    calls = 0

    async def sina_get(_url: str) -> str:
        nonlocal calls
        calls += 1
        return json.dumps([
            {
                "category": "new_ysbz", "name": "印刷包装",
                "avg_price": "4.9635", "avg_changeratio": "-0.0172674",
                "netamount": "-461088576.5600",
            },
            {
                "category": "new_dlhy", "name": "电力行业",
                "avg_price": "8.4666", "avg_changeratio": "0.0036282",
                "netamount": "1788897561.7100",
            },
            {
                "category": "new_jtys", "name": "交通运输",
                "avg_price": "7.2989", "avg_changeratio": "0.0158018",
                "netamount": "291120135.3500",
            },
        ])

    sina = SinaSectorProvider(
        http_get=sina_get,
        clock=lambda: datetime(2026, 12, 18, 14, 40, tzinfo=SHANGHAI),
        sleep=_no_sleep,
    )
    res = await sina.fetch(1)

    assert calls == 1
    assert res["source"] == "SINA"
    assert res["error"] is None
    assert [it["kind"] for it in res["items"]] == [KIND_GAINER, KIND_LOSER, KIND_INFLOW]
    assert res["items"][0]["code"] == "new_jtys"
    assert res["items"][0]["changePct"] == "1.58"
    assert res["items"][0]["marketCap"] is None
    assert res["items"][1]["code"] == "new_ysbz"
    assert res["items"][1]["changePct"] == "-1.73"
    assert res["items"][2]["code"] == "new_dlhy"
    assert res["items"][2]["mainNetInflow"] == "1788897561.7100"

    async def broken_sina(_url: str) -> str:
        raise RuntimeError("sina down")

    agg = MarketSectorAggregator(
        primary=SinaSectorProvider(http_get=broken_sina, sleep=_no_sleep),
        backup=_provider(lambda _url: _async_payload(_payload(_row("BK1575", "白酒Ⅲ")))),
    )
    fallback_res = await agg.fetch(5)
    assert fallback_res["source"] == "EASTMONEY"
    assert fallback_res["items"][0]["code"] == "BK1575"


async def _async_payload(text: str) -> str:
    return text
