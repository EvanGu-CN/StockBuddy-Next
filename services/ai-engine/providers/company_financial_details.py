"""Eastmoney F10 segment breakdown and three-statement core line-item adapters (A-share).

Two complementary adapters that stay strictly separated by ``(market, secid)``:

* :class:`EastmoneySegmentProvider`: reads ``BusinessAnalysis/PageAjax`` ``zygcfx``
  for product / region / industry revenue, share and gross margin (A-share interim &
  annual filings only; HK returns ``unsupported_market`` explicitly).
* :class:`EastmoneyStatementDetailsProvider`: reads ``ZYZBAjaxNew`` to detect
  ``ORG_TYPE`` (证券=1 / 保险=2 / 银行=3 / 通用=4) and latest report dates, then
  fetches ``zcfzbAjaxNew``, ``lrbAjaxNew`` and ``xjllbAjaxNew`` concurrently.

Hard rules (AGENTS.md):

* every missing or unparsable metric stays ``None`` — never ``0`` or carried over;
* every amount and derived metric uses ``Decimal`` and is emitted as plain decimal
  string in base unit (元);
* impairment sign conventions are preserved verbatim (never flipped silently);
* host whitelist + bounded timeout; ``(market, secid)`` is validated before I/O.
"""
from __future__ import annotations

import asyncio
import json
import logging
from datetime import datetime
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
from typing import Any, Awaitable, Callable
from urllib.parse import urlencode, urlparse

import httpx

from providers.company_fundamentals import (
    _date_of_report,
    _decimal,
    _num,
    _report_type,
)
from providers.eastmoney import (
    MARKET_A_SHARE,
    SHANGHAI,
    currency_of,
    to_eastmoney_secid,
)

logger = logging.getLogger(__name__)

A_SHARE_SEGMENT_ENDPOINT = (
    "https://emweb.securities.eastmoney.com/PC_HSF10/BusinessAnalysis/PageAjax"
)
A_SHARE_ZYZB_ENDPOINT = (
    "https://emweb.securities.eastmoney.com/PC_HSF10/NewFinanceAnalysis/ZYZBAjaxNew"
)
A_SHARE_BALANCE_ENDPOINT = (
    "https://emweb.securities.eastmoney.com/PC_HSF10/NewFinanceAnalysis/zcfzbAjaxNew"
)
A_SHARE_INCOME_ENDPOINT = (
    "https://emweb.securities.eastmoney.com/PC_HSF10/NewFinanceAnalysis/lrbAjaxNew"
)
A_SHARE_CASHFLOW_ENDPOINT = (
    "https://emweb.securities.eastmoney.com/PC_HSF10/NewFinanceAnalysis/xjllbAjaxNew"
)

ALLOWED_HOSTS = frozenset({"emweb.securities.eastmoney.com"})
DEFAULT_TIMEOUT_SECONDS = 5.0
MAX_SEGMENT_PERIODS = 4
MAX_SEGMENT_ITEMS_PER_DIM = 6
MAX_DETAIL_PERIODS = 6

_A_SHARE_EXCHANGE = {"0": "SZ", "1": "SH", "2": "BJ"}
_MAINOP_TYPE_KEYS = {"1": "byIndustry", "2": "byProduct", "3": "byRegion"}
ORG_TYPE_TO_COMPANY_TYPE = {"证券": 1, "保险": 2, "银行": 3, "通用": 4}

_BALANCE_FIELDS = (
    ("monetaryFunds", "MONETARYFUNDS"),
    ("accountsReceivable", "ACCOUNTS_RECE"),
    ("noteAccountsReceivable", "NOTE_ACCOUNTS_RECE"),
    ("inventory", "INVENTORY"),
    ("prepayment", "PREPAYMENT"),
    ("contractLiab", "CONTRACT_LIAB"),
    ("accountsPayable", "ACCOUNTS_PAYABLE"),
    ("shortLoan", "SHORT_LOAN"),
    ("noncurrentLiab1Y", "NONCURRENT_LIAB_1YEAR"),
    ("longLoan", "LONG_LOAN"),
    ("bondPayable", "BOND_PAYABLE"),
    ("leaseLiab", "LEASE_LIAB"),
    ("totalAssets", "TOTAL_ASSETS"),
    ("totalLiabilities", "TOTAL_LIABILITIES"),
    ("parentEquity", "TOTAL_PARENT_EQUITY"),
    ("loanAdvance", "LOAN_ADVANCE"),
    ("acceptDeposit", "ACCEPT_DEPOSIT"),
)
_INCOME_FIELDS = (
    ("researchExpense", "RESEARCH_EXPENSE"),
    ("assetImpairmentIncome", "ASSET_IMPAIRMENT_INCOME"),
    ("creditImpairmentIncome", "CREDIT_IMPAIRMENT_INCOME"),
    ("assetImpairmentLoss", "ASSET_IMPAIRMENT_LOSS"),
    ("creditImpairmentLoss", "CREDIT_IMPAIRMENT_LOSS"),
)
_CASHFLOW_FIELDS = (
    ("operatingCashFlow", "NETCASH_OPERATE"),
    ("investingCashFlow", "NETCASH_INVEST"),
    ("financingCashFlow", "NETCASH_FINANCE"),
    ("capex", "CONSTRUCT_LONG_ASSET"),
)


def _ensure_host(url: str) -> None:
    host = urlparse(url).hostname or ""
    if host not in ALLOWED_HOSTS:
        raise ValueError(f"financial details url host not allowed: {host}")


def _exchange_code(secid: str) -> str:
    prefix, code = secid.split(".", 1)
    exchange = _A_SHARE_EXCHANGE.get(prefix)
    if exchange is None:
        raise ValueError(f"unsupported A-share secid prefix: {prefix}")
    return f"{exchange}{code}"


def _ratio_to_pct(value: Any) -> str | None:
    dec = _decimal(value)
    if dec is None:
        return None
    return str((dec * Decimal(100)).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP))


def _rank_key(row: dict[str, Any]) -> tuple[int, int, Decimal]:
    raw_rank = row.get("RANK")
    try:
        rank = int(raw_rank) if raw_rank not in (None, "") else 9999
    except (TypeError, ValueError):
        rank = 9999
    revenue = _decimal(row.get("MAIN_BUSINESS_INCOME"))
    if revenue is None:
        return (rank, 1, Decimal(0))
    return (rank, 0, -revenue)


def _sum_present(values: list[str | None]) -> Decimal | None:
    present: list[Decimal] = []
    for raw in values:
        dec = _decimal(raw)
        if dec is not None:
            present.append(dec)
    if not present:
        return None
    total = Decimal(0)
    for dec in present:
        total += dec
    return total


def _plain_decimal(value: Decimal | None) -> str | None:
    if value is None or not value.is_finite():
        return None
    return format(value, "f")


def _safe_json_rows(raw: Any) -> list[dict[str, Any]]:
    if isinstance(raw, BaseException) or raw in (None, ""):
        return []
    try:
        document = json.loads(raw) if isinstance(raw, str) else raw
    except (TypeError, ValueError):
        return []
    rows = (document or {}).get("data") if isinstance(document, dict) else None
    if not isinstance(rows, list):
        return []
    return [row for row in rows if isinstance(row, dict)]


def parse_segment_payload(text: str, *, max_periods: int = 3) -> list[dict[str, Any]]:
    """Parse Eastmoney ``BusinessAnalysis/PageAjax`` ``zygcfx`` rows into period buckets."""
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("eastmoney segment payload is not json")
        return []
    rows = (document or {}).get("zygcfx") if isinstance(document, dict) else None
    if not isinstance(rows, list):
        return []

    by_date: dict[str, dict[str, list[dict[str, Any]]]] = {}
    for row in rows:
        if not isinstance(row, dict):
            continue
        report_date = _date_of_report(row.get("REPORT_DATE"))
        if report_date is None:
            continue
        dim_key = _MAINOP_TYPE_KEYS.get(str(row.get("MAINOP_TYPE") or "").strip())
        if dim_key is None:
            continue
        name = str(row.get("ITEM_NAME") or "").strip()
        if not name:
            continue
        date_str = report_date.isoformat()
        bucket = by_date.setdefault(date_str, {"byIndustry": [], "byProduct": [], "byRegion": []})
        bucket[dim_key].append(row)

    wanted = max(1, min(int(max_periods or 3), MAX_SEGMENT_PERIODS))
    periods: list[dict[str, Any]] = []
    for date_str in sorted(by_date, reverse=True)[:wanted]:
        report_date = datetime.strptime(date_str, "%Y-%m-%d").date()
        bucket = by_date[date_str]
        period: dict[str, Any] = {
            "reportDate": date_str,
            "reportType": _report_type(report_date, None),
            "byProduct": [],
            "byRegion": [],
            "byIndustry": [],
        }
        for dim_key in ("byProduct", "byRegion", "byIndustry"):
            sorted_rows = sorted(bucket[dim_key], key=_rank_key)[:MAX_SEGMENT_ITEMS_PER_DIM]
            parsed_items: list[dict[str, Any]] = []
            for row in sorted_rows:
                # Note: Eastmoney's real payload spells PROFIT as RPOFIT; support both.
                gross_profit_raw = row.get("MAIN_BUSINESS_RPOFIT")
                if gross_profit_raw is None:
                    gross_profit_raw = row.get("MAIN_BUSINESS_PROFIT")
                gross_ratio_raw = row.get("GROSS_RPOFIT_RATIO")
                if gross_ratio_raw is None:
                    gross_ratio_raw = row.get("GROSS_PROFIT_RATIO")
                parsed_items.append({
                    "name": str(row.get("ITEM_NAME") or "").strip(),
                    "revenue": _num(row.get("MAIN_BUSINESS_INCOME")),
                    "revenueRatioPct": _ratio_to_pct(row.get("MBI_RATIO")),
                    "cost": _num(row.get("MAIN_BUSINESS_COST")),
                    "grossProfit": _num(gross_profit_raw),
                    "grossMarginPct": _ratio_to_pct(gross_ratio_raw),
                })
            period[dim_key] = parsed_items
        if period["byProduct"] or period["byRegion"] or period["byIndustry"]:
            periods.append(period)
    return periods


def parse_zyzb_meta(text: str, *, limit: int = 4) -> tuple[str | None, int, list[str]]:
    """Extract ``(orgType, companyType, latestDates)`` from ``ZYZBAjaxNew`` payload."""
    rows = _safe_json_rows(text)
    if not rows:
        return None, 4, []
    org_type = str(rows[0].get("ORG_TYPE") or "").strip() or None
    company_type = ORG_TYPE_TO_COMPANY_TYPE.get(org_type or "", 4)
    seen: set[str] = set()
    dates: list[str] = []
    for row in rows:
        report_date = _date_of_report(row.get("REPORT_DATE"))
        if report_date is None:
            continue
        date_str = report_date.isoformat()
        if date_str in seen:
            continue
        seen.add(date_str)
        dates.append(date_str)
    dates.sort(reverse=True)
    wanted = max(1, min(int(limit or 4), MAX_DETAIL_PERIODS))
    return org_type, company_type, dates[:wanted]


def merge_statement_rows(
    balance_rows: list[dict[str, Any]],
    income_rows: list[dict[str, Any]],
    cashflow_rows: list[dict[str, Any]],
    *,
    company_type: int,
    currency: str = "CNY",
    limit: int = 4,
) -> list[dict[str, Any]]:
    """Merge balance, income and cashflow rows by report date and compute safe ratios."""
    merged: dict[str, dict[str, Any]] = {}

    def _ensure_period(row: dict[str, Any]) -> dict[str, Any] | None:
        report_date = _date_of_report(row.get("REPORT_DATE"))
        if report_date is None:
            return None
        date_str = report_date.isoformat()
        entry = merged.get(date_str)
        if entry is None:
            entry = {
                "reportDate": date_str,
                "reportType": _report_type(report_date, row.get("REPORT_TYPE")),
                "currency": currency,
            }
            merged[date_str] = entry
        elif row.get("REPORT_TYPE"):
            entry["reportType"] = _report_type(report_date, row.get("REPORT_TYPE"))
        return entry

    def _apply(rows: list[dict[str, Any]], fields: tuple[tuple[str, str], ...]) -> None:
        for row in rows:
            entry = _ensure_period(row)
            if entry is None:
                continue
            for out_key, src_key in fields:
                if out_key not in entry or entry[out_key] is None:
                    entry[out_key] = _num(row.get(src_key))

    _apply(balance_rows, _BALANCE_FIELDS)
    _apply(income_rows, _INCOME_FIELDS)
    _apply(cashflow_rows, _CASHFLOW_FIELDS)

    wanted = max(1, min(int(limit or 4), MAX_DETAIL_PERIODS))
    items: list[dict[str, Any]] = []
    for date_str in sorted(merged, reverse=True)[:wanted]:
        entry = merged[date_str]
        # Deterministic derived metrics apply strictly to general corporates (companyType=4).
        # Banks, insurers and brokers have distinct regulatory balance-sheet definitions.
        if company_type == 4:
            short_debt = _sum_present([entry.get("shortLoan"), entry.get("noncurrentLiab1Y")])
            interest_debt = _sum_present([
                entry.get("shortLoan"),
                entry.get("noncurrentLiab1Y"),
                entry.get("longLoan"),
                entry.get("bondPayable"),
                entry.get("leaseLiab"),
            ])
            cash = _decimal(entry.get("monetaryFunds"))
            cash_to_short: str | None = None
            if cash is not None and short_debt is not None and short_debt > 0:
                try:
                    cash_to_short = str(
                        (cash / short_debt).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
                    )
                except (InvalidOperation, ZeroDivisionError):
                    cash_to_short = None
            ocf = _decimal(entry.get("operatingCashFlow"))
            capex = _decimal(entry.get("capex"))
            fcf = (ocf - capex) if (ocf is not None and capex is not None) else None

            entry["shortTermDebt"] = _plain_decimal(short_debt)
            entry["interestBearingDebt"] = _plain_decimal(interest_debt)
            entry["cashToShortDebt"] = cash_to_short
            entry["freeCashFlow"] = _plain_decimal(fcf)
        else:
            entry["shortTermDebt"] = None
            entry["interestBearingDebt"] = None
            entry["cashToShortDebt"] = None
            entry["freeCashFlow"] = None

        items.append(entry)
    return items


class EastmoneySegmentProvider:
    """A-share segment breakdown (by product / region / industry) from Eastmoney F10."""

    def __init__(
        self,
        timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
        http_get: Callable[[str], Awaitable[str]] | None = None,
        clock: Callable[[], datetime] | None = None,
        max_periods: int = 3,
    ) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))
        self._max_periods = max(1, min(int(max_periods), MAX_SEGMENT_PERIODS))

    async def fetch(
        self, market: str, secid: str, max_periods: int | None = None
    ) -> dict[str, Any]:
        code = to_eastmoney_secid(market, secid)
        now = self._clock()
        if market != MARKET_A_SHARE:
            return {
                "market": market,
                "secid": secid,
                "currency": currency_of(market),
                "source": "EASTMONEY",
                "fetchedAt": now.isoformat(timespec="seconds"),
                "periods": [],
                "error": "unsupported_market",
            }
        wanted = max(1, min(int(max_periods or self._max_periods), MAX_SEGMENT_PERIODS))
        ex_code = _exchange_code(code)
        url = f"{A_SHARE_SEGMENT_ENDPOINT}?{urlencode({'code': ex_code})}"
        text = await self._get_text(url)
        periods = parse_segment_payload(text, max_periods=wanted)
        return {
            "market": market,
            "secid": secid,
            "currency": currency_of(market),
            "source": "EASTMONEY",
            "fetchedAt": now.isoformat(timespec="seconds"),
            "periods": periods,
            "error": None if periods else "segment_breakdown_unavailable",
        }

    async def _get_text(self, url: str) -> str:
        _ensure_host(url)
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(
                url,
                headers={
                    "Referer": "https://emweb.securities.eastmoney.com/",
                    "User-Agent": "Mozilla/5.0",
                },
            )
            response.raise_for_status()
            return response.text


class EastmoneyStatementDetailsProvider:
    """A-share three-statement core line items from Eastmoney F10."""

    def __init__(
        self,
        timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
        http_get: Callable[[str], Awaitable[str]] | None = None,
        clock: Callable[[], datetime] | None = None,
        max_periods: int = 4,
    ) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))
        self._max_periods = max(1, min(int(max_periods), MAX_DETAIL_PERIODS))

    async def fetch(
        self, market: str, secid: str, limit: int | None = None
    ) -> dict[str, Any]:
        code = to_eastmoney_secid(market, secid)
        now = self._clock()
        if market != MARKET_A_SHARE:
            return {
                "market": market,
                "secid": secid,
                "currency": currency_of(market),
                "source": "EASTMONEY",
                "orgType": None,
                "companyType": None,
                "fetchedAt": now.isoformat(timespec="seconds"),
                "items": [],
                "error": "unsupported_market",
            }
        wanted = max(1, min(int(limit or self._max_periods), MAX_DETAIL_PERIODS))
        ex_code = _exchange_code(code)
        zyzb_url = f"{A_SHARE_ZYZB_ENDPOINT}?{urlencode({'type': '0', 'code': ex_code})}"
        zyzb_text = await self._get_text(zyzb_url)
        org_type, company_type, dates = parse_zyzb_meta(zyzb_text, limit=wanted)
        if not dates:
            return {
                "market": market,
                "secid": secid,
                "currency": currency_of(market),
                "source": "EASTMONEY",
                "orgType": org_type,
                "companyType": company_type,
                "fetchedAt": now.isoformat(timespec="seconds"),
                "items": [],
                "error": "financial_details_unavailable",
            }

        dates_param = ",".join(dates)
        common_params = {
            "companyType": str(company_type),
            "reportDateType": "0",
            "reportType": "1",
            "dates": dates_param,
            "code": ex_code,
        }
        bal_url = f"{A_SHARE_BALANCE_ENDPOINT}?{urlencode(common_params)}"
        inc_url = f"{A_SHARE_INCOME_ENDPOINT}?{urlencode(common_params)}"
        cf_url = f"{A_SHARE_CASHFLOW_ENDPOINT}?{urlencode(common_params)}"

        bal_raw, inc_raw, cf_raw = await asyncio.gather(
            self._get_text(bal_url),
            self._get_text(inc_url),
            self._get_text(cf_url),
            return_exceptions=True,
        )
        for label, raw in (("balance", bal_raw), ("income", inc_raw), ("cashflow", cf_raw)):
            if isinstance(raw, BaseException):
                logger.warning("eastmoney %s statement fetch failed for %s: %s", label, secid, raw)

        items = merge_statement_rows(
            _safe_json_rows(bal_raw),
            _safe_json_rows(inc_raw),
            _safe_json_rows(cf_raw),
            company_type=company_type,
            currency=currency_of(market),
            limit=wanted,
        )
        return {
            "market": market,
            "secid": secid,
            "currency": currency_of(market),
            "source": "EASTMONEY",
            "orgType": org_type,
            "companyType": company_type,
            "fetchedAt": now.isoformat(timespec="seconds"),
            "items": items,
            "error": None if items else "financial_details_unavailable",
        }

    async def _get_text(self, url: str) -> str:
        _ensure_host(url)
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(
                url,
                headers={
                    "Referer": "https://emweb.securities.eastmoney.com/",
                    "User-Agent": "Mozilla/5.0",
                },
            )
            response.raise_for_status()
            return response.text
