import json
from decimal import Decimal

import pytest

from providers.eastmoney import (
    EastmoneyQuoteProvider,
    build_quote_url,
    ensure_whitelisted,
    to_eastmoney_secid,
)


def _payload(*rows: dict) -> str:
    return json.dumps({"rc": 0, "data": {"total": len(rows), "diff": list(rows)}}, ensure_ascii=False)


def _row(code: str, market_id: int, name: str, last, **extra) -> dict:
    row = {"f12": code, "f13": market_id, "f14": name, "f2": last}
    row.update(extra)
    return row


def test_secid_mapping_keeps_a_and_hk_apart():
    assert to_eastmoney_secid("A_SHARE", "1.601318") == "1.601318"
    assert to_eastmoney_secid("HK_STOCK", "116.00700") == "116.00700"
    with pytest.raises(ValueError):
        to_eastmoney_secid("A_SHARE", "116.00700")
    with pytest.raises(ValueError):
        to_eastmoney_secid("HK_STOCK", "1.601318")
    with pytest.raises(ValueError):
        to_eastmoney_secid("US_STOCK", "105.AAPL")


def test_url_is_whitelisted_and_carries_formatted_decimals():
    url = build_quote_url(["1.601318", "116.00700"])
    assert url.startswith("https://push2.eastmoney.com/api/qt/ulist.np/get?")
    assert "fltt=2" in url
    assert "secids=1.601318%2C116.00700" in url
    ensure_whitelisted(url)
    with pytest.raises(ValueError):
        ensure_whitelisted("https://evil.example.com/api/qt/ulist.np/get")


async def test_fetch_parses_fields_and_keeps_missing_as_none():
    body = _payload(
        _row("601318", 1, "中国平安", 55.03, f3=1.23, f4=0.67, f9=9.8, f18=54.36,
             f20=1050000000000.0, f21=980000000000.0, f23=1.05, f40="-"),
        _row("00700", 116, "腾讯控股", 339.6, f3=-0.64, f4=-2.2, f9=11.23, f18=341.8,
             f20=3087862000000.0, f21=3087862000000.0, f23=2.19, f40=1.57),
    )
    provider = EastmoneyQuoteProvider()

    async def fake_get(url: str) -> str:
        return body

    provider.http_get = fake_get
    items = await provider.fetch([
        {"market": "A_SHARE", "secid": "1.601318"},
        {"market": "HK_STOCK", "secid": "116.00700"},
    ])

    a_share, hk = items
    assert a_share["market"] == "A_SHARE" and a_share["currency"] == "CNY"
    assert a_share["price"] == Decimal("55.03")
    assert a_share["pe"] == Decimal("9.8")
    assert a_share["pb"] == Decimal("1.05")
    assert a_share["market_cap"] == Decimal("1050000000000.0")
    # "-" from the upstream is a missing value, never zero
    assert a_share["dividend_yield"] is None

    assert hk["market"] == "HK_STOCK" and hk["currency"] == "HKD"
    assert hk["price"] == Decimal("339.6")
    assert hk["dividend_yield"] == Decimal("1.57")
    assert hk["change_pct"] == Decimal("-0.64")


async def test_fetch_reports_unknown_entity_without_filling_numbers():
    provider = EastmoneyQuoteProvider()

    async def fake_get(url: str) -> str:
        return _payload(_row("601318", 1, "中国平安", 55.03))

    provider.http_get = fake_get
    items = await provider.fetch([
        {"market": "A_SHARE", "secid": "1.601318"},
        {"market": "A_SHARE", "secid": "1.600519"},
    ])

    assert items[0]["price"] == Decimal("55.03")
    assert items[1]["error"] == "quote_not_found"
    assert "price" not in items[1]
