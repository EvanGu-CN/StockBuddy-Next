"""自选动态：巨潮 orgId 过滤、公告分类、金额提取，以及单只失败不拖累整条流。"""
from __future__ import annotations

import pytest

from providers.cninfo_filings import (
    CninfoFilings,
    classify,
    ensure_cninfo_host,
    epoch_ms_to_iso,
    extract_amount,
    parse_org_id,
    split_secid,
)
from providers.watchlist_news import WatchlistNewsProvider, hkex_classify, normalize_hkex_time
from tests.conftest import post_json


def _announcement(code: str, title: str, millis: int = 1795795200000, url: str = "finalpage/a.PDF"):
    return {"secCode": code, "announcementTitle": title,
            "announcementTime": millis, "adjunctUrl": url}


def test_only_matching_company_rows_are_kept():
    payload = {"announcements": [
        _announcement("600519", "贵州茅台2026年中期利润分配方案公告"),
        _announcement("600030", "中信证券董事会决议公告"),  # 别家公告必须剔除
        _announcement("600519", ""),
    ]}

    rows = CninfoFilings.parse_feed(payload, "1.600519")

    assert len(rows) == 1
    assert rows[0]["title"].startswith("贵州茅台")
    assert rows[0]["market"] == "A_SHARE"
    assert rows[0]["eventType"] == "DIVIDEND"
    assert rows[0]["url"].startswith("https://static.cninfo.com.cn/")


def test_org_id_lookup_only_accepts_the_exact_code():
    payload = [{"code": "600519", "orgId": "gssh0600519", "zwjc": "贵州茅台"},
               {"code": "600859", "orgId": "gssh0600859"}]

    assert parse_org_id(payload, "600519") == "gssh0600519"
    assert parse_org_id(payload, "600000") is None
    assert parse_org_id(None, "600519") is None


def test_security_id_validation():
    assert split_secid("1.600519") == ("1", "600519")
    assert split_secid("0.000001") == ("0", "000001")
    for rejected in ("116.02318", "1.60051", "1.ABCDEF", "600519"):
        with pytest.raises(ValueError):
            split_secid(rejected)


def test_only_cninfo_hosts_are_allowed():
    ensure_cninfo_host("https://static.cninfo.com.cn/finalpage/a.PDF")
    with pytest.raises(ValueError):
        ensure_cninfo_host("https://push2.eastmoney.com/api/qt/ulist.np/get")


def test_event_type_classification_is_keyword_based():
    assert classify("2026年年度报告") == "ANNUAL_REPORT"
    assert classify("2026年半年度报告") == "INTERIM_REPORT"
    assert classify("2026年第三季度业绩报告") == "QUARTERLY_REPORT"
    assert classify("重大诉讼进展公告") == "LITIGATION"
    assert classify("关于回购股份的公告") == "BUYBACK"
    assert classify("某事项的提示性公告") == "ANNOUNCEMENT"


def test_amount_is_extracted_only_with_an_explicit_unit():
    assert extract_amount("拟每10股派发现金红利 30.5 元") == "30.5"
    assert extract_amount("回购金额不超过 10 亿元") == "1000000000"
    assert extract_amount("董事会决议公告") is None


def test_epoch_conversion_uses_shanghai_time():
    assert epoch_ms_to_iso(1795795200000) == "2026-11-28T00:00:00+08:00"
    assert epoch_ms_to_iso(None) is None
    assert epoch_ms_to_iso("bad") is None


def test_hkex_time_keeps_unknown_as_none():
    assert normalize_hkex_time("05/12/2026 17:00") == "2026-12-05T17:00:00+08:00"
    assert normalize_hkex_time("") is None
    assert normalize_hkex_time("not-a-date") is None
    assert hkex_classify("Annual Report 2026") == "ANNUAL_REPORT"


async def test_feed_sorts_by_time_and_reports_per_item_failures():
    class _Cninfo:
        async def fetch_feed(self, secid, limit=10):
            if secid == "1.600519":
                return [{"market": "A_SHARE", "secid": secid, "title": "贵州茅台中期分红",
                         "url": "https://static.cninfo.com.cn/a.PDF",
                         "publishedAt": "2026-11-28T00:00:00+08:00",
                         "eventType": "DIVIDEND", "keyAmount": "30500000000", "source": "CNINFO"}]
            return []

    provider = WatchlistNewsProvider(cninfo=_Cninfo(), hkex=object())  # hkex 不被调用

    result = await provider.fetch(
        [{"market": "A_SHARE", "secid": "1.600519", "stockName": "贵州茅台"},
         {"market": "A_SHARE", "secid": "1.000001", "stockName": "平安银行"}],
        per_item=5,
    )

    assert len(result["items"]) == 1
    assert result["items"][0]["stockName"] == "贵州茅台"
    assert {failure["secid"] for failure in result["failures"]} == {"1.000001"}


async def test_item_limit_is_capped():
    provider = WatchlistNewsProvider(cninfo=object(), hkex=object())

    result = await provider.fetch(
        [{"market": "A_SHARE", "secid": f"1.{index:06d}", "stockName": f"股票{index}"} for index in range(12)],
        per_item=99,
    )

    assert result["perItem"] == 10
    assert result["skipped"] == 4


def test_route_returns_the_provider_payload(client):
    class _Stub:
        async def fetch(self, items, per_item):
            return {"source": "CNINFO+HKEX", "items": [{"title": items[0]["stockName"]}],
                    "failures": [], "skipped": 0, "perItem": per_item}

    client.app.state.watchlist_news_provider = _Stub()
    response = post_json(client, "/internal/v1/research/watchlist-news",
                         {"items": [{"market": "A_SHARE", "secid": "1.600519", "stockName": "贵州茅台"}],
                          "perItem": 5}, headers={})

    assert response.status_code == 200
    assert response.json()["items"][0]["title"] == "贵州茅台"


async def test_concurrent_fetch_isolates_slow_timeout_and_caches_success():
    import asyncio
    import time

    calls = {"fast": 0}

    class _MixedCninfo:
        async def fetch_feed(self, secid, limit=10):
            if secid == "1.600519":
                calls["fast"] += 1
                await asyncio.sleep(0.05)
                return [{"market": "A_SHARE", "secid": secid, "title": "贵州茅台公告",
                         "url": "https://static.cninfo.com.cn/a.PDF",
                         "publishedAt": "2026-12-01T00:00:00+08:00",
                         "eventType": "ANNOUNCEMENT", "keyAmount": None, "source": "CNINFO"}]
            await asyncio.sleep(1.5)
            return []

    provider = WatchlistNewsProvider(
        cninfo=_MixedCninfo(),
        hkex=object(),
        per_item_timeout_seconds=0.25,
        cache_ttl_seconds=30.0,
    )
    started = time.perf_counter()
    result = await provider.fetch([
        {"market": "A_SHARE", "secid": "1.600519", "stockName": "贵州茅台"},
        {"market": "A_SHARE", "secid": "1.000001", "stockName": "慢速标的"},
    ])
    elapsed = time.perf_counter() - started

    assert elapsed < 0.9
    assert len(result["items"]) == 1
    assert result["failures"] == [{"secid": "1.000001", "stockName": "慢速标的", "reason": "upstream_timeout"}]

    # 成功的标的在 TTL 内直接命中缓存
    cached = await provider.fetch([{"market": "A_SHARE", "secid": "1.600519", "stockName": "贵州茅台"}])
    assert len(cached["items"]) == 1
    assert calls["fast"] == 1
