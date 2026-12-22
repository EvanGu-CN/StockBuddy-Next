"""Eastmoney F10 fundamental summary adapter (A-share + HK).

Two upstream shapes, one unified contract:

* A-share ``ZYZBAjaxNew`` returns a flat ``data[]`` of report periods with named
  fields (``TOTALOPERATEREVE`` / ``PARENTNETPROFIT`` / ``ROEJQ`` / ``EPSJB`` /
  ``BPS`` / ``TOTALOPERATEREVETZ`` / ``PARENTNETPROFITTZ``);
* HK ``GetZYZB`` returns a transposed table — the first row is the header, each
  following row is one period whose values are keyed by header position, and
  amounts carry a Chinese unit suffix (``亿`` / ``万``).

Hard rules (AGENTS.md / design doc §5.2, §7.10):

* every missing or unparsable metric stays ``None`` — never ``0`` and never a
  value carried over from another period;
* amounts are emitted as plain decimal strings in the base unit (元);
* ``(market, secid)`` is validated before any network call and A/H never merge;
* top-level ``currency`` is the security trading currency (``HKD`` for ``HK_STOCK``),
  while each item's ``currency`` is the statement reporting currency (Eastmoney
  ``GetZYZB`` normalizes ``(元)`` metrics to ``CNY`` unless explicit HKD/USD metadata
  or headers are present).
"""
from __future__ import annotations

import json
import logging
from datetime import datetime
from decimal import Decimal, InvalidOperation
from typing import Any, Awaitable, Callable
from urllib.parse import urlencode, urlparse

import httpx

from providers.eastmoney import (
    MARKET_A_SHARE,
    MARKET_HK_STOCK,
    SHANGHAI,
    currency_of,
    to_eastmoney_secid,
)

logger = logging.getLogger(__name__)

A_SHARE_FUNDAMENTAL_ENDPOINT = (
    "https://emweb.securities.eastmoney.com/PC_HSF10/NewFinanceAnalysis/ZYZBAjaxNew"
)
HK_FUNDAMENTAL_ENDPOINT = (
    "https://emweb.securities.eastmoney.com/PC_HKF10/NewFinancialAnalysis/GetZYZB"
)
ALLOWED_FUNDAMENTAL_HOSTS = frozenset({"emweb.securities.eastmoney.com"})
DEFAULT_TIMEOUT_SECONDS = 3.0
DEFAULT_MAX_PERIODS = 8
MAX_PERIODS = 12

_A_SHARE_EXCHANGE = {"0": "SZ", "1": "SH", "2": "BJ"}

# Order matters: "半年报" also contains "年报", so interim labels are matched first.
_REPORT_LABELS = (
    ("一季报", "Q1"),
    ("第一季度", "Q1"),
    ("半年报", "H1"),
    ("中报", "H1"),
    ("三季报", "Q3"),
    ("第三季度", "Q3"),
    ("年报", "ANNUAL"),
    ("年度", "ANNUAL"),
)
_MONTH_REPORT_TYPE = {3: "Q1", 6: "H1", 9: "Q3", 12: "ANNUAL"}

_HK_FIELDS = {
    "revenue": ("营业总收入(元)", "营业总收入("),
    "netProfit": ("归母净利润", None),
    "roe": ("平均净资产收益率(%)", "平均净资产收益率"),
    "eps": ("基本每股收益(元)", "基本每股收益"),
    "bvps": ("每股净资产(元)", "每股净资产"),
    "revenueYoy": ("营业总收入同比增长(%)", "营业总收入同比增长"),
    "profitYoy": ("归母净利润同比增长(%)", "归母净利润同比增长"),
}

_UNIT_MULTIPLIERS = (
    ("万亿", Decimal(10) ** 12),
    ("亿", Decimal(10) ** 8),
    ("万", Decimal(10) ** 4),
)
_MISSING_TOKENS = ("", "-", "--", "None", "null")


class EastmoneyFundamentalProvider:
    """Report-period key metrics for one ``(market, secid)`` entity."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None,
                 clock: Callable[[], datetime] | None = None,
                 max_periods: int = DEFAULT_MAX_PERIODS) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))
        self._max_periods = max(1, min(max_periods, MAX_PERIODS))

    async def fetch(self, market: str, secid: str, limit: int | None = None) -> dict[str, Any]:
        code = to_eastmoney_secid(market, secid)  # validates market + secid shape
        wanted = max(1, min(int(limit or self._max_periods), MAX_PERIODS))

        now = self._clock()
        url = build_fundamental_url(market, code)
        text = await self._get_text(url)
        items = (parse_a_share_payload(text) if market == MARKET_A_SHARE
                 else parse_hk_payload(text))[:wanted]
        return {
            "market": market,
            "secid": secid,
            "currency": currency_of(market),
            "source": "EASTMONEY",
            "fetchedAt": now.isoformat(timespec="seconds"),
            "items": items,
            "error": None if items else "fundamentals_unavailable",
        }

    async def _get_text(self, url: str) -> str:
        ensure_fundamental_host(url)
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(url, headers={
                "Referer": "https://emweb.securities.eastmoney.com/",
                "User-Agent": "Mozilla/5.0",
            })
            response.raise_for_status()
            return response.text


def build_fundamental_url(market: str, secid: str) -> str:
    prefix, code = secid.split(".", 1)
    if market == MARKET_A_SHARE:
        exchange = _A_SHARE_EXCHANGE.get(prefix)
        if exchange is None:
            raise ValueError(f"unsupported A-share secid prefix: {prefix}")
        return f"{A_SHARE_FUNDAMENTAL_ENDPOINT}?{urlencode({'type': '0', 'code': f'{exchange}{code}'})}"
    if market == MARKET_HK_STOCK:
        return f"{HK_FUNDAMENTAL_ENDPOINT}?{urlencode({'code': code})}"
    raise ValueError(f"unsupported market: {market}")


def ensure_fundamental_host(url: str) -> None:
    host = urlparse(url).hostname or ""
    if host not in ALLOWED_FUNDAMENTAL_HOSTS:
        raise ValueError(f"fundamental url host not allowed: {host}")


def parse_a_share_payload(text: str) -> list[dict[str, Any]]:
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("eastmoney A-share fundamentals payload is not json")
        return []

    rows = (document or {}).get("data") or []
    if not isinstance(rows, list):
        return []

    items: list[dict[str, Any]] = []
    for row in rows:
        if not isinstance(row, dict):
            continue
        report_date = _date_of_report(row.get("REPORT_DATE"))
        if report_date is None:
            continue
        items.append({
            "reportDate": report_date.isoformat(),
            "reportType": _report_type(report_date, row.get("REPORT_TYPE")),
            "currency": _currency(row.get("CURRENCY"), "CNY"),
            "revenue": _num(row.get("TOTALOPERATEREVE")),
            "netProfit": _num(row.get("PARENTNETPROFIT")),
            "roe": _num(row.get("ROEJQ")),
            "eps": _num(row.get("EPSJB")),
            "bvps": _num(row.get("BPS")),
            "revenueYoy": _num(row.get("TOTALOPERATEREVETZ")),
            "profitYoy": _num(row.get("PARENTNETPROFITTZ")),
            "deductNetProfit": _num(row.get("KCFJCXSYJLR")),
            "deductProfitYoy": _num(row.get("KCFJCXSYJLRTZ")),
            "grossMargin": _num(row.get("XSMLL")),
            "netMargin": _num(row.get("XSJLL")),
            "ocfPerShare": _num(row.get("MGJYXJJE")),
            "ocfPerShareYoy": _num(row.get("MGJYXJJETZ")),
            "ocfToNetProfit": _num(row.get("NCO_NETPROFIT")),
            "debtRatio": _num(row.get("ZCFZL")),
            "taxRate": _num(row.get("TAXRATE")),
            "qRevenueYoy": _num(row.get("DJD_TOI_YOY")),
            "qProfitYoy": _num(row.get("DJD_DPNP_YOY")),
            "qProfitQoq": _num(row.get("DJD_DPNP_QOQ")),
            "nbvLife": _num(row.get("NBV_LIFE")),
            "nbvRate": _num(row.get("NBV_RATE")),
            "earnedPremium": _num(row.get("EARNED_PREMIUM")),
            "netRoi": _num(row.get("NET_ROI")),
        })
    return _sorted(items)


def parse_hk_payload(text: str) -> list[dict[str, Any]]:
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("eastmoney HK fundamentals payload is not json")
        return []

    data = (document or {}).get("data") or {}
    table = data.get("zyzb_abgq") or []
    if not isinstance(table, list) or len(table) < 2:
        return []

    headers = [str(cell).strip() for cell in table[0]]
    index = {key: _header_index(headers, exact, prefix) for key, (exact, prefix) in _HK_FIELDS.items()}
    report_currency = _detect_hk_currency(data, headers)

    items: list[dict[str, Any]] = []
    for row in table[1:]:
        if not isinstance(row, list) or not row:
            continue
        report_date = _date_of_short(row[0])
        if report_date is None:
            continue
        items.append({
            "reportDate": report_date.isoformat(),
            "reportType": _report_type(report_date, None),
            "currency": report_currency,
            "revenue": _scaled(_at(row, index["revenue"])),
            "netProfit": _scaled(_at(row, index["netProfit"])),
            "roe": _num(_at(row, index["roe"])),
            "eps": _num(_at(row, index["eps"])),
            "bvps": _num(_at(row, index["bvps"])),
            "revenueYoy": _num(_at(row, index["revenueYoy"])),
            "profitYoy": _num(_at(row, index["profitYoy"])),
        })
    return _sorted(items)


def _sorted(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    return sorted(items, key=lambda item: item["reportDate"], reverse=True)


def _header_index(headers: list[str], exact: str | None, prefix: str | None) -> int | None:
    if exact is not None and exact in headers:
        return headers.index(exact)
    if prefix is not None:
        for position, header in enumerate(headers):
            if header.startswith(prefix):
                return position
    return None


def _at(row: list[Any], position: int | None) -> Any:
    if position is None or position >= len(row):
        return None
    return row[position]


def _report_type(report_date, label: Any) -> str:
    text = str(label or "").strip()
    for token, code in _REPORT_LABELS:
        if token in text:
            return code
    return _MONTH_REPORT_TYPE.get(report_date.month, "OTHER")


def _currency(value: Any, default: str) -> str:
    text = str(value or "").strip().upper()
    return text if text in ("CNY", "HKD") else default


def _detect_hk_currency(data: dict[str, Any], headers: list[str]) -> str:
    candidates = [
        data.get(key)
        for key in ("currency", "CURRENCY", "bz", "BZ", "reportCurrency", "REPORT_CURRENCY", "currType", "hb", "HB")
    ]
    candidates.append(" ".join(headers))
    for candidate in candidates:
        text = str(candidate or "").strip().upper()
        if not text:
            continue
        if "HKD" in text or "港币" in text or "港元" in text:
            return "HKD"
        if "USD" in text or "美元" in text:
            return "USD"
        if "CNY" in text or "RMB" in text or "人民币" in text:
            return "CNY"
    # Eastmoney PC_HKF10 GetZYZB emits "(元)" headers normalized into CNY.
    return "CNY"


def _num(value: Any) -> str | None:
    number = _decimal(value)
    return None if number is None else format(number, "f")


def _scaled(value: Any) -> str | None:
    """Parses eastmoney's humanised amounts (``6085.79亿``) into plain 元 strings."""
    text = str(value).strip() if value is not None else ""
    if text in _MISSING_TOKENS:
        return None
    multiplier = Decimal(1)
    for suffix, factor in _UNIT_MULTIPLIERS:
        if text.endswith(suffix):
            multiplier = factor
            text = text[: -len(suffix)]
            break
    number = _decimal(text)
    if number is None:
        return None
    return format((number * multiplier).normalize(), "f")


def _decimal(value: Any) -> Decimal | None:
    if value is None or isinstance(value, bool):
        return None
    if isinstance(value, Decimal):
        return value if value.is_finite() else None
    text = str(value).strip()
    if text in _MISSING_TOKENS:
        return None
    try:
        number = Decimal(text)
    except InvalidOperation:
        return None
    return number if number.is_finite() else None


def _date_of_report(value: Any):
    text = str(value or "").strip()
    if not text:
        return None
    head = text.split(" ", 1)[0]
    try:
        return datetime.strptime(head, "%Y-%m-%d").date()
    except ValueError:
        return None


def _date_of_short(value: Any):
    """HK rows use a two-digit year, e.g. ``26-09-30``."""
    text = str(value or "").strip()
    if not text:
        return None
    for pattern in ("%y-%m-%d", "%Y-%m-%d"):
        try:
            return datetime.strptime(text, pattern).date()
        except ValueError:
            continue
    return None
