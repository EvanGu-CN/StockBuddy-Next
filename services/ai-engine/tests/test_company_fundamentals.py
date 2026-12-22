"""Fundamental summary adapter: field mapping, unit scaling, missing stays None."""
from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone

import pytest

from providers.company_fundamentals import (
    EastmoneyFundamentalProvider,
    build_fundamental_url,
    ensure_fundamental_host,
    parse_a_share_payload,
    parse_hk_payload,
)
from tests.conftest import post_json

SHANGHAI = timezone(timedelta(hours=8))

_A_DEFAULT = {
    "SECURITY_CODE": "601318",
    "SECURITY_NAME_ABBR": "中国平安",
    "REPORT_DATE": "2026-09-30 00:00:00",
    "REPORT_TYPE": "三季报",
    "CURRENCY": "CNY",
    "TOTALOPERATEREVE": 728134000000,
    "PARENTNETPROFIT": 96645000000,
    "ROEJQ": 9.4,
    "EPSJB": 5.55,
    "BPS": 57.674287607687,
    "TOTALOPERATEREVETZ": -12.582659015055,
    "PARENTNETPROFITTZ": -27.255825856567,
}

_HK_HEADERS = [
    "每股指标",
    "基本每股收益(元)",
    "每股净资产(元)",
    "成长能力指标",
    "营业总收入(元)",
    "归母净利润",
    "营业总收入同比增长(%)",
    "归母净利润同比增长(%)",
    "平均净资产收益率(%)",
]


def _a_payload(*rows: dict) -> str:
    return json.dumps({"pages": 1, "data": list(rows)}, ensure_ascii=False)


def _a_row(**overrides) -> dict:
    row = dict(_A_DEFAULT)
    row.update(overrides)
    return row


def _hk_payload(*rows: list) -> str:
    return json.dumps({"status": 1, "data": {"zyzb_abgq": [_HK_HEADERS, *rows]}},
                      ensure_ascii=False)


def _hk_row(report_date: str, eps, bvps, revenue, net_profit, revenue_yoy, profit_yoy, roe) -> list:
    return [report_date, eps, bvps, report_date, revenue, net_profit, revenue_yoy, profit_yoy, roe]


def test_a_share_payload_maps_every_metric_and_keeps_decimals_as_strings():
    items = parse_a_share_payload(_a_payload(_a_row()))

    assert len(items) == 1
    item = items[0]
    assert item["reportDate"] == "2026-09-30"
    assert item["reportType"] == "Q3"
    assert item["currency"] == "CNY"
    assert item["revenue"] == "728134000000"
    assert item["netProfit"] == "96645000000"
    assert item["roe"] == "9.4"
    assert item["eps"] == "5.55"
    assert item["bvps"] == "57.674287607687"
    assert item["revenueYoy"] == "-12.582659015055"
    assert item["profitYoy"] == "-27.255825856567"


def test_missing_metrics_stay_none_and_are_never_zero():
    items = parse_a_share_payload(_a_payload(_a_row(ROEJQ=None, EPSJB=None, TOTALOPERATEREVETZ=None)))

    assert items[0]["roe"] is None
    assert items[0]["eps"] is None
    assert items[0]["revenueYoy"] is None
    assert items[0]["revenue"] == "728134000000"


def test_a_share_payload_maps_extended_quality_and_insurance_metrics():
    row = _a_row(
        KCFJCXSYJLR=91587000000,
        KCFJCXSYJLRTZ=-35.53,
        XSJLL=16.28,
        XSMLL=None,
        MGJYXJJE=31.31,
        MGJYXJJETZ=66.66,
        NCO_NETPROFIT=4.78,
        ZCFZL=89.80,
        TAXRATE=9.57,
        DJD_TOI_YOY=-54.04,
        DJD_DPNP_YOY=-93.74,
        DJD_DPNP_QOQ=-93.99,
        NBV_LIFE=30987000000,
        NBV_RATE=24,
        EARNED_PREMIUM=422944000000,
        NET_ROI=3.33,
    )
    item = parse_a_share_payload(_a_payload(row))[0]
    assert item["deductNetProfit"] == "91587000000"
    assert item["deductProfitYoy"] == "-35.53"
    assert item["netMargin"] == "16.28"
    assert item["grossMargin"] is None
    assert item["ocfPerShare"] == "31.31"
    assert item["ocfToNetProfit"] == "4.78"
    assert item["debtRatio"] == "89.8"
    assert item["taxRate"] == "9.57"
    assert item["qRevenueYoy"] == "-54.04"
    assert item["qProfitYoy"] == "-93.74"
    assert item["qProfitQoq"] == "-93.99"
    assert item["nbvLife"] == "30987000000"
    assert item["nbvRate"] == "24"
    assert item["earnedPremium"] == "422944000000"
    assert item["netRoi"] == "3.33"


def test_report_type_prefers_the_label_and_never_confuses_interim_with_annual():
    assert parse_a_share_payload(_a_payload(_a_row(REPORT_TYPE="2026半年报")))[0]["reportType"] == "H1"
    assert parse_a_share_payload(_a_payload(_a_row(REPORT_TYPE="2026年报")))[0]["reportType"] == "ANNUAL"
    assert parse_a_share_payload(_a_payload(_a_row(REPORT_TYPE="2026一季报")))[0]["reportType"] == "Q1"
    # unknown label falls back to the period-end month, never to a guessed quarter
    assert parse_a_share_payload(_a_payload(
        _a_row(REPORT_TYPE="", REPORT_DATE="2026-06-30 00:00:00")))[0]["reportType"] == "H1"


def test_periods_are_sorted_newest_first():
    items = parse_a_share_payload(_a_payload(
        _a_row(REPORT_DATE="2025-12-31 00:00:00", REPORT_TYPE="年报"),
        _a_row(REPORT_DATE="2026-09-30 00:00:00", REPORT_TYPE="三季报"),
        _a_row(REPORT_DATE="2026-06-30 00:00:00", REPORT_TYPE="中报"),
    ))

    assert [item["reportDate"] for item in items] == ["2026-09-30", "2026-06-30", "2025-12-31"]


def test_rows_without_a_usable_report_date_are_dropped():
    payload = _a_payload(_a_row(REPORT_DATE=""), _a_row(REPORT_DATE="not-a-date"), _a_row())
    assert len(parse_a_share_payload(payload)) == 1


def test_hk_payload_scales_chinese_units_and_keeps_missing_as_none():
    items = parse_hk_payload(_hk_payload(
        _hk_row("26-09-30", "19.6970", "--", "6085.79亿", "1777.27亿", "9.1827", "6.6904", "15.0251"),
        _hk_row("26-06-30", "12.6390", "--", "4012.43亿", "1141.15亿", "10.0725", "10.3104", "9.8"),
    ))

    latest = items[0]
    assert latest["reportDate"] == "2026-09-30"
    assert latest["reportType"] == "Q3"
    assert latest["currency"] == "CNY"
    assert latest["revenue"] == "608579000000"
    assert latest["netProfit"] == "177727000000"
    assert latest["eps"] == "19.6970"
    assert latest["bvps"] is None  # upstream "--" is missing, never 0
    assert latest["roe"] == "15.0251"
    assert latest["revenueYoy"] == "9.1827"
    assert latest["profitYoy"] == "6.6904"
    assert items[1]["reportDate"] == "2026-06-30"
    assert items[1]["reportType"] == "H1"


def test_hk_payload_without_table_is_empty():
    assert parse_hk_payload("not json") == []
    assert parse_hk_payload(json.dumps({"data": {"zyzb_abgq": []}})) == []


def test_hk_payload_detects_cny_reporting_currency_from_metadata_or_headers():
    row = _hk_row("26-09-30", "19.6970", "--", "6085.79亿", "1777.27亿", "9.18", "6.69", "15.03")
    by_field = json.dumps({"status": 1, "data": {"bz": "人民币", "zyzb_abgq": [_HK_HEADERS, row]}}, ensure_ascii=False)
    assert parse_hk_payload(by_field)[0]["currency"] == "CNY"

    cny_headers = [cell.replace("(元)", "(人民币元)") for cell in _HK_HEADERS]
    by_header = json.dumps({"status": 1, "data": {"zyzb_abgq": [cny_headers, row]}}, ensure_ascii=False)
    assert parse_hk_payload(by_header)[0]["currency"] == "CNY"

    by_hkd = json.dumps({"status": 1, "data": {"bz": "港元", "zyzb_abgq": [_HK_HEADERS, row]}}, ensure_ascii=False)
    assert parse_hk_payload(by_hkd)[0]["currency"] == "HKD"

    usd_headers = [cell.replace("(元)", "(USD)") for cell in _HK_HEADERS]
    by_usd = json.dumps({"status": 1, "data": {"zyzb_abgq": [usd_headers, row]}}, ensure_ascii=False)
    assert parse_hk_payload(by_usd)[0]["currency"] == "USD"


def test_urls_are_whitelisted_and_carry_the_exchange_prefixed_code():
    a_url = build_fundamental_url("A_SHARE", "1.601318")
    assert a_url.startswith("https://emweb.securities.eastmoney.com/PC_HSF10/NewFinanceAnalysis/ZYZBAjaxNew?")
    assert "code=SH601318" in a_url
    assert "code=SZ000001" in build_fundamental_url("A_SHARE", "0.000001")
    assert "code=00700" in build_fundamental_url("HK_STOCK", "116.00700")

    ensure_fundamental_host(a_url)
    with pytest.raises(ValueError):
        ensure_fundamental_host("https://evil.example.com/PC_HSF10/NewFinanceAnalysis/ZYZBAjaxNew")
    with pytest.raises(ValueError):
        build_fundamental_url("US_STOCK", "105.AAPL")


async def test_fetch_returns_unified_contract_for_both_markets():
    provider = EastmoneyFundamentalProvider(
        clock=lambda: datetime(2026, 12, 4, 11, 30, tzinfo=SHANGHAI))

    async def a_get(url: str) -> str:
        assert "code=SH601318" in url
        return _a_payload(_a_row())

    provider.http_get = a_get
    a_result = await provider.fetch("A_SHARE", "1.601318", 4)
    assert a_result["currency"] == "CNY"
    assert a_result["source"] == "EASTMONEY"
    assert a_result["fetchedAt"] == "2026-12-04T11:30:00+08:00"
    assert a_result["error"] is None
    assert a_result["items"][0]["reportType"] == "Q3"

    async def hk_get(url: str) -> str:
        assert "code=00700" in url
        return _hk_payload(_hk_row("26-09-30", "19.6970", "--", "6085.79亿", "1777.27亿", "9.18", "6.69", "15.03"))

    provider.http_get = hk_get
    hk_result = await provider.fetch("HK_STOCK", "116.00700", 4)
    assert hk_result["currency"] == "HKD"
    assert hk_result["items"][0]["currency"] == "CNY"
    assert hk_result["items"][0]["revenue"] == "608579000000"


async def test_fetch_respects_limit_and_reports_unavailable_explicitly():
    provider = EastmoneyFundamentalProvider()

    async def fake_get(url: str) -> str:
        return _a_payload(
            _a_row(REPORT_DATE="2026-09-30 00:00:00"),
            _a_row(REPORT_DATE="2026-06-30 00:00:00", REPORT_TYPE="中报"),
        )

    provider.http_get = fake_get
    assert len((await provider.fetch("A_SHARE", "1.601318", 1))["items"]) == 1

    async def empty_get(url: str) -> str:
        return _a_payload()

    provider.http_get = empty_get
    result = await provider.fetch("A_SHARE", "1.601318")
    assert result["items"] == []
    assert result["error"] == "fundamentals_unavailable"


async def test_invalid_target_is_rejected_before_any_network_call():
    provider = EastmoneyFundamentalProvider()

    async def boom(url: str) -> str:  # pragma: no cover - must never run
        raise AssertionError("network must not be touched for an invalid target")

    provider.http_get = boom
    with pytest.raises(ValueError):
        await provider.fetch("A_SHARE", "116.00700")
    with pytest.raises(ValueError):
        await provider.fetch("HK_STOCK", "1.601318")


def test_endpoint_requires_hmac(client):
    response = client.post("/internal/v1/company/fundamentals",
                           json={"market": "A_SHARE", "secid": "1.601318"})
    assert response.status_code == 401


def test_endpoint_serves_the_provider_contract(client):
    class _StubFundamentals:
        async def fetch(self, market: str, secid: str, limit: int):
            return {"market": market, "secid": secid, "currency": "CNY",
                    "source": "EASTMONEY", "fetchedAt": "2026-12-04T11:30:00+08:00",
                    "items": [{"reportDate": "2026-09-30", "reportType": "Q3",
                               "currency": "CNY", "revenue": "728134000000",
                               "netProfit": "96645000000", "roe": "9.4", "eps": "5.55",
                               "bvps": "57.674287607687", "revenueYoy": "-12.58",
                               "profitYoy": "-27.25"}],
                    "error": None}

    client.app.state.fundamental_provider = _StubFundamentals()

    response = post_json(client, "/internal/v1/company/fundamentals",
                         {"market": "A_SHARE", "secid": "1.601318", "limit": 4}, headers={})

    assert response.status_code == 200
    body = response.json()
    assert body["currency"] == "CNY"
    assert body["items"][0]["revenue"] == "728134000000"
    assert body["items"][0]["bvps"] == "57.674287607687"


def test_endpoint_rejects_invalid_market_with_400(client):
    response = post_json(client, "/internal/v1/company/fundamentals",
                         {"market": "A_SHARE", "secid": "116.00700"}, headers={})
    assert response.status_code == 400
