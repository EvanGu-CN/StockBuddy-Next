"""CNINFO (巨潮资讯) filing adapter for A-share disclosures.

The public query endpoint filters by ``stock=<code>,<orgId>`` — a bare ``<code>,`` does **not**
filter and returns the whole market, so the organisation id is resolved first (and cached).
A missing orgId is reported as an unavailable source instead of returning other companies'
announcements.

Hard rules: host whitelist, bounded timeout, every number stays a decimal string, and a
missing field is ``None`` (never ``0``).
"""
from __future__ import annotations

import logging
import re
from datetime import datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
from typing import Any
from urllib.parse import urlparse

import httpx

logger = logging.getLogger(__name__)

SHANGHAI = timezone(timedelta(hours=8))

CNINFO_QUERY_URL = "https://www.cninfo.com.cn/new/hisAnnouncement/query"
CNINFO_ORG_LOOKUP_URL = "https://www.cninfo.com.cn/new/information/topSearch/query"
_STATIC_PREFIX = "https://static.cninfo.com.cn/"
ALLOWED_HOSTS = frozenset({"www.cninfo.com.cn", "static.cninfo.com.cn"})
_HEADERS = {
    "User-Agent": "Mozilla/5.0 StockBuddy-Next",
    "Referer": "https://www.cninfo.com.cn/",
}

SOURCE = "CNINFO"
DEFAULT_TYPE_FILTER = "category_ndbg_szsh;category_bndbg_szsh;"
PERIODIC_CATEGORY_FILTER = (
    "category_ndbg_szsh;category_bndbg_szsh;category_sjdbg_szsh;category_yjdbg_szsh"
)
_MISSING_TOKENS = ("", "-", "--", "None", "null")

# 按标题关键词分类，便于「自选动态」给出可读的事件类型（不臆造未披露的内容）。
_TYPE_RULES: tuple[tuple[str, str], ...] = (
    # 顺序有意义：「半年度」必须先于「年度」，「季度」要先于「业绩」
    ("半年度", "INTERIM_REPORT"),
    ("中期报告", "INTERIM_REPORT"),
    ("季度", "QUARTERLY_REPORT"),
    ("年度", "ANNUAL_REPORT"),
    ("业绩预告", "EARNINGS_FORECAST"),
    ("业绩快报", "EARNINGS_FLASH"),
    ("利润分配", "DIVIDEND"),
    ("分红", "DIVIDEND"),
    ("回购", "BUYBACK"),
    ("增持", "INCREASE_HOLDING"),
    ("减持", "DECREASE_HOLDING"),
    ("股权激励", "EQUITY_INCENTIVE"),
    ("重大合同", "MAJOR_CONTRACT"),
    ("诉讼", "LITIGATION"),
    ("仲裁", "LITIGATION"),
    ("担保", "GUARANTEE"),
    ("质押", "PLEDGE"),
    ("关联交易", "RELATED_PARTY"),
    ("停牌", "SUSPENSION"),
    ("问询", "INQUIRY"),
    ("处罚", "PENALTY"),
    ("董事会", "BOARD_RESOLUTION"),
    ("股东大会", "SHAREHOLDER_MEETING"),
)

_AMOUNT_PATTERN = re.compile(r"(\d+(?:\.\d+)?)\s*(亿元|万元|元|亿|万)")


def split_secid(secid: str) -> tuple[str, str]:
    try:
        exchange, code = secid.split(".", 1)
    except ValueError as exc:
        raise ValueError(f"invalid A-share secid: {secid}") from exc
    if exchange not in ("0", "1", "2"):
        raise ValueError(f"unsupported A-share exchange prefix: {exchange}")
    if len(code) != 6 or not code.isdigit():
        raise ValueError(f"invalid A-share code: {secid}")
    return exchange, code


def ensure_cninfo_host(url: str) -> None:
    host = urlparse(url).hostname or ""
    if host not in ALLOWED_HOSTS:
        raise ValueError(f"cninfo url host not allowed: {host}")


def classify(title: str) -> str:
    for marker, label in _TYPE_RULES:
        if marker in title:
            return label
    return "ANNOUNCEMENT"


def extract_amount(title: str) -> str | None:
    """金额只从标题原文提取，并标注来源，不做换算或推测。"""
    match = _AMOUNT_PATTERN.search(title or "")
    if match is None:
        return None
    try:
        value = Decimal(match.group(1))
    except InvalidOperation:
        return None
    unit = match.group(2)
    multiplier = {"亿元": Decimal(100000000), "亿": Decimal(100000000),
                  "万元": Decimal(10000), "万": Decimal(10000),
                  "元": Decimal(1)}[unit]
    return format(value * multiplier, "f")


def epoch_ms_to_iso(value: Any) -> str | None:
    if value is None:
        return None
    try:
        millis = int(value)
    except (TypeError, ValueError):
        return None
    if millis <= 0:
        return None
    try:
        return datetime.fromtimestamp(millis / 1000, tz=SHANGHAI).isoformat(timespec="seconds")
    except (OverflowError, OSError, ValueError):
        return None


def parse_org_id(payload: Any, code: str) -> str | None:
    """巨潮 orgId 查询返回数组；只接受代码完全一致的条目。"""
    items = payload if isinstance(payload, list) else (payload or {}).get("data") or []
    if not isinstance(items, list):
        return None
    for item in items:
        if not isinstance(item, dict):
            continue
        if str(item.get("code") or "").strip() != code:
            continue
        org_id = str(item.get("orgId") or "").strip()
        if org_id:
            return org_id
    return None


class CninfoFilings:
    def __init__(self, timeout_seconds: float = 10.0) -> None:
        self._timeout = timeout_seconds
        self._org_cache: dict[str, str | None] = {}

    async def resolve_org_id(self, code: str) -> str | None:
        if code in self._org_cache:
            return self._org_cache[code]
        try:
            async with httpx.AsyncClient(timeout=self._timeout) as client:
                response = await client.post(CNINFO_ORG_LOOKUP_URL,
                                             data={"keyWord": code, "maxNum": "10"},
                                             headers=_HEADERS)
                response.raise_for_status()
                payload = response.json()
        except Exception as exc:
            logger.warning("cninfo org lookup failed for %s: %s", code, exc)
            return None
        org_id = parse_org_id(payload, code)
        self._org_cache[code] = org_id
        return org_id

    async def fetch(self, secid: str, limit: int = 20,
                    type_filter: str = DEFAULT_TYPE_FILTER) -> list[dict[str, Any]]:
        """年度/半年度报告模式，保留给既有研究链路使用。"""
        return await self.fetch_feed(secid, limit=limit, type_filter=type_filter)

    async def fetch_periodic_reports(self, secid: str, limit: int = 20) -> list[dict[str, Any]]:
        """拉取年报 / 中报 / 一季报 / 三季报定期报告列表。"""
        return await self.fetch_feed(secid, limit=limit, type_filter=PERIODIC_CATEGORY_FILTER)

    async def fetch_feed(self, secid: str, limit: int = 10,
                         type_filter: str = "") -> list[dict[str, Any]]:
        """``type_filter`` 为空表示全部公告类型（通过 ``category`` 参数筛选定期报告）。"""
        _, code = split_secid(secid)
        org_id = await self.resolve_org_id(code)
        if org_id is None:
            # 拿不到 orgId 时不能退化成「全市场公告」，直接返回空并由调用方标注源不可用
            logger.warning("cninfo orgId unavailable for %s, returning empty feed", secid)
            return []
        exchange, _ = split_secid(secid)
        column = "sse" if exchange in ("1", "2") else "szse"
        form = {
            "pageNum": "1",
            "pageSize": str(limit),
            "column": column,
            "tabName": "fulltext",
            "plate": "",
            "stock": f"{code},{org_id}",
            "searchkey": "",
            "secdate": "",
            "tdate": "",
            "category": type_filter,
            "type": "",
        }
        try:
            async with httpx.AsyncClient(timeout=self._timeout) as client:
                response = await client.post(CNINFO_QUERY_URL, data=form, headers=_HEADERS)
                response.raise_for_status()
                payload = response.json()
        except Exception as exc:
            logger.warning("cninfo fetch failed for %s: %s", secid, exc)
            return []
        return self.parse_feed(payload, secid)

    @staticmethod
    def parse_feed(payload: dict[str, Any], secid: str) -> list[dict[str, Any]]:
        results: list[dict[str, Any]] = []
        for announcement in (payload or {}).get("announcements") or []:
            if not isinstance(announcement, dict):
                continue
            # 防御：上游若忽略 stock 过滤，这里再按代码剔除，绝不把别家公告算进自选
            sec_code = str(announcement.get("secCode") or "").strip()
            expected = secid.split(".", 1)[-1]
            if sec_code and sec_code != expected:
                continue
            title = str(announcement.get("announcementTitle") or "").strip()
            if not title:
                continue
            url = announcement.get("adjunctUrl") or ""
            if url and not url.startswith("http"):
                url = _STATIC_PREFIX + str(url).lstrip("/")
            results.append({
                "market": "A_SHARE",
                "secid": secid,
                "title": title,
                "url": url,
                "publishedAt": epoch_ms_to_iso(announcement.get("announcementTime")),
                "eventType": classify(title),
                "keyAmount": extract_amount(title),
                "source": SOURCE,
            })
        return results
