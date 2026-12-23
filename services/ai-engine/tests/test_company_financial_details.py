"""Unit tests for Eastmoney F10 segment breakdown & three-statement details adapters."""
from __future__ import annotations

import json

import pytest

from evidence.providers import (
    FinancialDetailsEvidenceProvider,
    SegmentBreakdownEvidenceProvider,
)
from evidence.tools import EvidenceToolbox
from providers.company_financial_details import (
    EastmoneySegmentProvider,
    EastmoneyStatementDetailsProvider,
    parse_segment_payload,
    parse_zyzb_meta,
)


def _catl_segment_payload() -> str:
    return json.dumps({
        "zygcfx": [
            {
                "REPORT_DATE": "2026-06-30 00:00:00",
                "MAINOP_TYPE": "2",
                "ITEM_NAME": "动力电池系统",
                "MAIN_BUSINESS_INCOME": 192124890000,
                "MBI_RATIO": 0.693801,
                "MAIN_BUSINESS_COST": 152492120000,
                "MAIN_BUSINESS_RPOFIT": 39632770000,
                "GROSS_RPOFIT_RATIO": 0.206287,
                "RANK": 1,
            },
            {
                "REPORT_DATE": "2026-06-30 00:00:00",
                "MAINOP_TYPE": "2",
                "ITEM_NAME": "储能电池系统",
                "MAIN_BUSINESS_INCOME": 53260967000,
                "MBI_RATIO": 0.192336,
                "MAIN_BUSINESS_COST": None,
                "MAIN_BUSINESS_PROFIT": 12760100000,
                "GROSS_PROFIT_RATIO": 0.239577,
                "RANK": 2,
            },
            {
                "REPORT_DATE": "2026-06-30 00:00:00",
                "MAINOP_TYPE": "3",
                "ITEM_NAME": "境内",
                "MAIN_BUSINESS_INCOME": 189787392000,
                "MBI_RATIO": 0.685359,
                "GROSS_RPOFIT_RATIO": 0.211557,
                "RANK": 1,
            },
            {
                "REPORT_DATE": "2026-06-30 00:00:00",
                "MAINOP_TYPE": "3",
                "ITEM_NAME": "境外",
                "MAIN_BUSINESS_INCOME": 87129188000,
                "MBI_RATIO": 0.314641,
                "GROSS_RPOFIT_RATIO": None,
                "RANK": 2,
            },
            {
                "REPORT_DATE": "2025-12-31 00:00:00",
                "MAINOP_TYPE": "1",
                "ITEM_NAME": "电气机械及器材制造业",
                "MAIN_BUSINESS_INCOME": 362013000000,
                "MBI_RATIO": 1.0,
                "GROSS_RPOFIT_RATIO": 0.2444,
                "RANK": 1,
            },
        ]
    }, ensure_ascii=False)


def test_parse_segment_payload_handles_rpofit_typo_and_missing_values():
    periods = parse_segment_payload(_catl_segment_payload(), max_periods=2)
    assert [p["reportDate"] for p in periods] == ["2026-06-30", "2025-12-31"]
    h1 = periods[0]
    assert h1["reportType"] == "H1"
    power = h1["byProduct"][0]
    assert power["name"] == "动力电池系统"
    assert power["revenue"] == "192124890000"
    assert power["revenueRatioPct"] == "69.38"
    assert power["grossProfit"] == "39632770000"
    assert power["grossMarginPct"] == "20.63"
    # Compatible with standard PROFIT spelling and keeps missing cost as None
    ess = h1["byProduct"][1]
    assert ess["cost"] is None
    assert ess["grossProfit"] == "12760100000"
    assert ess["grossMarginPct"] == "23.96"
    # Missing gross margin stays None, never 0
    overseas = h1["byRegion"][1]
    assert overseas["grossMarginPct"] is None


async def test_segment_provider_rejects_hk_explicitly_and_validates_scope():
    called = False

    async def fake_get(url: str) -> str:
        nonlocal called
        called = True
        return "{}"

    provider = EastmoneySegmentProvider(http_get=fake_get)
    hk_res = await provider.fetch("HK_STOCK", "116.03750")
    assert hk_res["error"] == "unsupported_market"
    assert hk_res["periods"] == []
    assert called is False

    with pytest.raises(ValueError):
        await provider.fetch("A_SHARE", "116.03750")
    assert called is False


def test_parse_zyzb_meta_maps_org_types():
    payload = json.dumps({
        "data": [
            {"ORG_TYPE": "保险", "REPORT_DATE": "2026-09-30 00:00:00"},
            {"ORG_TYPE": "保险", "REPORT_DATE": "2026-09-30 00:00:00"},
            {"ORG_TYPE": "保险", "REPORT_DATE": "2026-06-30 00:00:00"},
        ]
    }, ensure_ascii=False)
    org_type, company_type, dates = parse_zyzb_meta(payload, limit=4)
    assert org_type == "保险"
    assert company_type == 2
    assert dates == ["2026-09-30", "2026-06-30"]


async def test_statement_details_general_corporate_computes_decimal_metrics():
    async def fake_get(url: str) -> str:
        if "ZYZBAjaxNew" in url:
            return json.dumps({"data": [
                {"ORG_TYPE": "通用", "REPORT_DATE": "2026-09-30 00:00:00"},
            ]}, ensure_ascii=False)
        assert "companyType=4" in url
        if "zcfzbAjaxNew" in url:
            return json.dumps({"data": [{
                "REPORT_DATE": "2026-09-30 00:00:00",
                "REPORT_TYPE": "三季报",
                "MONETARYFUNDS": 369800000000,
                "ACCOUNTS_RECE": 112900000000,
                "INVENTORY": 144700000000,
                "CONTRACT_LIAB": 40600000000,
                "SHORT_LOAN": 40000000000,
                "NONCURRENT_LIAB_1YEAR": 10000000000,
                "LONG_LOAN": 76000000000,
                "BOND_PAYABLE": 52000000000,
                "LEASE_LIAB": 4000000000,
            }]}, ensure_ascii=False)
        if "lrbAjaxNew" in url:
            return json.dumps({"data": [{
                "REPORT_DATE": "2026-09-30 00:00:00",
                "RESEARCH_EXPENSE": 18500000000,
                "ASSET_IMPAIRMENT_INCOME": -3595000000,
                "CREDIT_IMPAIRMENT_INCOME": -642000000,
            }]}, ensure_ascii=False)
        if "xjllbAjaxNew" in url:
            return json.dumps({"data": [{
                "REPORT_DATE": "2026-09-30 00:00:00",
                "NETCASH_OPERATE": 61600000000,
                "NETCASH_INVEST": -57400000000,
                "NETCASH_FINANCE": 35200000000,
                "CONSTRUCT_LONG_ASSET": 42100000000,
            }]}, ensure_ascii=False)
        raise AssertionError(f"unexpected url: {url}")

    provider = EastmoneyStatementDetailsProvider(http_get=fake_get)
    res = await provider.fetch("A_SHARE", "0.300750", limit=2)
    assert res["error"] is None
    assert res["orgType"] == "通用"
    assert res["companyType"] == 4
    item = res["items"][0]
    assert item["shortTermDebt"] == "50000000000"
    assert item["interestBearingDebt"] == "182000000000"
    assert item["cashToShortDebt"] == "7.40"
    assert item["freeCashFlow"] == "19500000000"
    # Sign preserved verbatim for new accounting standard impairment line items
    assert item["assetImpairmentIncome"] == "-3595000000"
    assert item["creditImpairmentIncome"] == "-642000000"


async def test_statement_details_financial_institution_skips_corporate_debt_and_degrades_single_fault():
    async def fake_get(url: str) -> str:
        if "ZYZBAjaxNew" in url:
            return json.dumps({"data": [
                {"ORG_TYPE": "银行", "REPORT_DATE": "2026-09-30 00:00:00"},
            ]}, ensure_ascii=False)
        assert "companyType=3" in url
        if "zcfzbAjaxNew" in url:
            return json.dumps({"data": [{
                "REPORT_DATE": "2026-09-30 00:00:00",
                "LOAN_ADVANCE": 7191994000000,
                "ACCEPT_DEPOSIT": 10336364000000,
                "BOND_PAYABLE": 141592000000,
            }]}, ensure_ascii=False)
        if "lrbAjaxNew" in url:
            return json.dumps({"data": [{
                "REPORT_DATE": "2026-09-30 00:00:00",
                "CREDIT_IMPAIRMENT_LOSS": 41775000000,
            }]}, ensure_ascii=False)
        if "xjllbAjaxNew" in url:
            raise RuntimeError("cashflow timeout")
        raise AssertionError(f"unexpected url: {url}")

    provider = EastmoneyStatementDetailsProvider(http_get=fake_get)
    res = await provider.fetch("A_SHARE", "1.600036", limit=2)
    assert res["error"] is None
    assert res["companyType"] == 3
    item = res["items"][0]
    assert item["creditImpairmentLoss"] == "41775000000"
    assert item["interestBearingDebt"] is None
    assert item["shortTermDebt"] is None
    assert item["freeCashFlow"] is None
    assert item.get("operatingCashFlow") is None


async def test_evidence_providers_and_toolbox_dispatch():
    async def seg_get(url: str) -> str:
        return _catl_segment_payload()

    async def stmt_get(url: str) -> str:
        if "ZYZBAjaxNew" in url:
            return json.dumps({"data": [{"ORG_TYPE": "通用", "REPORT_DATE": "2026-09-30 00:00:00"}]})
        if "zcfzbAjaxNew" in url:
            return json.dumps({"data": [{"REPORT_DATE": "2026-09-30 00:00:00", "INVENTORY": 144700000000,
                                         "ACCOUNTS_RECE": 112900000000, "CONTRACT_LIAB": 40600000000}]})
        if "lrbAjaxNew" in url:
            return json.dumps({"data": [{"REPORT_DATE": "2026-09-30 00:00:00",
                                         "ASSET_IMPAIRMENT_INCOME": -3595000000}]})
        return json.dumps({"data": [{"REPORT_DATE": "2026-09-30 00:00:00",
                                     "NETCASH_OPERATE": 61600000000, "CONSTRUCT_LONG_ASSET": 42100000000}]})

    toolbox = EvidenceToolbox(
        financial_details_provider=EastmoneyStatementDetailsProvider(http_get=stmt_get),
        segment_provider=EastmoneySegmentProvider(http_get=seg_get),
    )
    names = {s["function"]["name"] for s in toolbox.specs()}
    assert {"financial_details", "segment_breakdown"}.issubset(names)

    task = {"market": "A_SHARE", "secid": "0.300750", "stockName": "宁德时代"}
    det_items, det_detail = await toolbox.dispatch("financial_details", task, {})
    seg_items, seg_detail = await toolbox.dispatch("segment_breakdown", task, {})

    assert det_detail["hits"] == 1 and det_items[0].chunk_uid.startswith("findet:")
    assert det_items[0].source_type == "FINANCIAL_DETAILS"
    assert "应收账款=1,129.00亿元" in det_items[0].content
    assert "资产减值损失(负为损失)=-35.95亿元" in det_items[0].content
    assert "自由现金流(经营现金流-资本开支)=195.00亿元" in det_items[0].content

    assert seg_detail["hits"] == 1 and seg_items[0].chunk_uid.startswith("seg:")
    assert seg_items[0].source_type == "SEGMENT_BREAKDOWN"
    assert "【按产品】动力电池系统：收入1,921.25亿元（占比69.38%，毛利率20.63%）" in seg_items[0].content
    assert "【按地区】" in seg_items[0].content
    assert "季报不强制披露分部毛利率" in seg_items[0].content
