"""Valuation history (A-share daily PE/PB) and HKD/CNY FX adapter.

Two independent, tightly scoped data sources:

* Eastmoney ``RPT_VALUEANALYSIS_DET`` — one row per trading day with ``PE_TTM``,
  ``PB_MRQ`` and ``CLOSE_PRICE``. The report only covers A-shares; HK entities get
  an explicit ``valuation_history_unavailable`` instead of a guessed series.
* Sina ``hq_str_HKDCNY`` — real-time HKD/CNY mid quote used by the A/H premium.

Hard rules (design doc §7.4, §7.9, §7.10):

* a missing POINT stays ``None`` — no interpolation, no forward fill;
* A/H are separate entities, so an A-share series can never be served for an HK code;
* every number is emitted as a plain decimal string.
"""
from __future__ import annotations

import asyncio
import json
import logging
import re
import time
from datetime import date, datetime
from decimal import Decimal, InvalidOperation
from typing import Any, Awaitable, Callable
from urllib.parse import urlencode, urlparse

import httpx

from providers.eastmoney import MARKET_A_SHARE, SHANGHAI, currency_of, to_eastmoney_secid

logger = logging.getLogger(__name__)

VALUATION_HISTORY_ENDPOINT = "https://datacenter-web.eastmoney.com/api/data/v1/get"
FX_ENDPOINT = "https://hq.sinajs.cn/list="

ALLOWED_VALUATION_HOSTS = frozenset({"datacenter-web.eastmoney.com"})
ALLOWED_FX_HOSTS = frozenset({"hq.sinajs.cn"})

DEFAULT_TIMEOUT_SECONDS = 5.0
DEFAULT_CACHE_TTL_SECONDS = 3600
DEFAULT_YEARS = 5
MAX_YEARS = 10
PAGE_SIZE = 500
MAX_PAGES = 8
_MISSING_TOKENS = ("", "-", "--", "None", "null")

_FX_PATTERN = re.compile(r'hq_str_([A-Za-z0-9_]+)="([^"]*)"')


class EastmoneyValuationHistoryProvider:
    """Daily PE/PB series for one A-share entity."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None,
                 clock: Callable[[], datetime] | None = None,
                 cache_ttl_seconds: int = DEFAULT_CACHE_TTL_SECONDS) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))
        self._cache_ttl = max(0, int(cache_ttl_seconds))
        # 按 (market, secid, years) 严格隔离，严禁跨 A/H 实体共享缓存
        self._cache: dict[tuple[str, str, int], tuple[float, dict[str, Any]]] = {}

    async def fetch(self, market: str, secid: str, years: int = DEFAULT_YEARS) -> dict[str, Any]:
        code = to_eastmoney_secid(market, secid)
        window = max(1, min(int(years or DEFAULT_YEARS), MAX_YEARS))
        now = self._clock()

        if market != MARKET_A_SHARE:
            return self._payload(market, secid, window, now, [],
                                 "valuation_history_unavailable")

        cache_key = (market, secid, window)
        if self._cache_ttl > 0:
            cached = self._cache.get(cache_key)
            if cached is not None and cached[0] > time.monotonic():
                return dict(cached[1], items=list(cached[1]["items"]))

        numeric = code.split(".", 1)[1]
        cutoff = _shift_years(now.date(), window)
        items: list[dict[str, Any]] = []
        seen: set[str] = set()

        def _merge(batch: list[dict[str, Any]]) -> None:
            for item in batch:
                if item["tradeDate"] not in seen:
                    seen.add(item["tradeDate"])
                    items.append(item)

        if self.http_get is not None:
            first_text = await self._get_text(build_history_url(numeric, cutoff, 1))
            first_batch, total_pages = _parse_history_page(first_text)
            _merge(first_batch)
            if len(first_batch) >= PAGE_SIZE:
                limit_pages = min(total_pages, MAX_PAGES) if total_pages > 1 else MAX_PAGES
                if total_pages > 1:
                    rest = await asyncio.gather(*[
                        self._get_text(build_history_url(numeric, cutoff, page))
                        for page in range(2, limit_pages + 1)
                    ])
                    for text in rest:
                        _merge(parse_history_payload(text))
                else:
                    for page in range(2, limit_pages + 1):
                        text = await self._get_text(build_history_url(numeric, cutoff, page))
                        batch = parse_history_payload(text)
                        if not batch:
                            break
                        _merge(batch)
                        if len(batch) < PAGE_SIZE:
                            break
        else:
            headers = {
                "Referer": "https://data.eastmoney.com/",
                "User-Agent": "Mozilla/5.0",
            }
            async with httpx.AsyncClient(timeout=self._timeout, headers=headers) as client:
                async def _fetch_page(page_no: int) -> str:
                    url = build_history_url(numeric, cutoff, page_no)
                    ensure_valuation_host(url)
                    response = await client.get(url)
                    response.raise_for_status()
                    return response.text

                first_text = await _fetch_page(1)
                first_batch, total_pages = _parse_history_page(first_text)
                _merge(first_batch)
                if len(first_batch) >= PAGE_SIZE:
                    limit_pages = min(total_pages, MAX_PAGES) if total_pages > 1 else MAX_PAGES
                    if total_pages > 1:
                        rest = await asyncio.gather(*[
                            _fetch_page(page) for page in range(2, limit_pages + 1)
                        ])
                        for text in rest:
                            _merge(parse_history_payload(text))
                    else:
                        for page in range(2, limit_pages + 1):
                            batch = parse_history_payload(await _fetch_page(page))
                            if not batch:
                                break
                            _merge(batch)
                            if len(batch) < PAGE_SIZE:
                                break

        items.sort(key=lambda item: item["tradeDate"], reverse=True)
        payload = self._payload(market, secid, window, now, items,
                                None if items else "valuation_history_unavailable")
        if items and self._cache_ttl > 0:
            self._cache[cache_key] = (time.monotonic() + self._cache_ttl,
                                      dict(payload, items=list(items)))
        return payload

    def _payload(self, market: str, secid: str, years: int, now: datetime,
                 items: list[dict[str, Any]], error: str | None) -> dict[str, Any]:
        return {
            "market": market,
            "secid": secid,
            "currency": currency_of(market),
            "years": years,
            "source": "EASTMONEY",
            "fetchedAt": now.isoformat(timespec="seconds"),
            "items": items,
            "error": error,
        }

    async def _get_text(self, url: str) -> str:
        ensure_valuation_host(url)
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(url, headers={
                "Referer": "https://data.eastmoney.com/",
                "User-Agent": "Mozilla/5.0",
            })
            response.raise_for_status()
            return response.text


class SinaFxProvider:
    """HKD/CNY spot rate from Sina's ``hq_str_`` feed."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None,
                 clock: Callable[[], datetime] | None = None) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))

    async def fetch(self, base: str = "HKD", quote: str = "CNY") -> dict[str, Any]:
        pair = f"{(base or '').strip().upper()}{(quote or '').strip().upper()}"
        if not re.fullmatch(r"[A-Z]{6}", pair):
            raise ValueError(f"unsupported fx pair: {base}/{quote}")

        url = f"{FX_ENDPOINT}{pair}"
        text = await self._get_text(url)
        rate = parse_sina_fx(text)
        now = self._clock()
        if rate is None:
            return {"base": pair[:3], "quote": pair[3:], "rate": None, "asOf": None,
                    "source": "SINA", "fetchedAt": now.isoformat(timespec="seconds"),
                    "error": "fx_unavailable"}
        return {"base": pair[:3], "quote": pair[3:], "rate": rate["rate"], "asOf": rate["asOf"],
                "source": "SINA", "fetchedAt": now.isoformat(timespec="seconds"), "error": None}

    async def _get_text(self, url: str) -> str:
        ensure_fx_host(url)
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(url, headers={
                "Referer": "https://finance.sina.com.cn",
                "User-Agent": "Mozilla/5.0",
            })
            response.raise_for_status()
            # the feed is GBK; only ASCII digits/commas are parsed, so a lossy decode is fine
            return response.content.decode("gbk", errors="replace")


def build_history_url(numeric_code: str, cutoff: date, page: int) -> str:
    query = urlencode({
        "reportName": "RPT_VALUEANALYSIS_DET",
        "columns": "SECURITY_CODE,TRADE_DATE,PE_TTM,PB_MRQ,CLOSE_PRICE",
        "filter": f'(SECURITY_CODE="{numeric_code}")(TRADE_DATE>=\'{cutoff.isoformat()}\')',
        "pageNumber": str(page),
        "pageSize": str(PAGE_SIZE),
        "sortColumns": "TRADE_DATE",
        "sortTypes": "-1",
        "source": "WEB",
        "client": "WEB",
    })
    return f"{VALUATION_HISTORY_ENDPOINT}?{query}"


def _parse_history_page(text: str) -> tuple[list[dict[str, Any]], int]:
    """Parse one page of ``RPT_VALUEANALYSIS_DET`` and return ``(items, total_pages)``."""
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("eastmoney valuation history payload is not json")
        return [], 1
    result = (document or {}).get("result") or {}
    try:
        total_pages = max(1, int(result.get("pages") or 1))
    except (TypeError, ValueError):
        total_pages = 1
    return parse_history_payload(text), total_pages


def parse_history_payload(text: str) -> list[dict[str, Any]]:
    """Rows without a usable trade date — or without both PE and PB — are dropped."""
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("eastmoney valuation history payload is not json")
        return []

    result = (document or {}).get("result") or {}
    rows = result.get("data") or []
    if not isinstance(rows, list):
        return []

    items: list[dict[str, Any]] = []
    for row in rows:
        if not isinstance(row, dict):
            continue
        trade_date = _date_of(row.get("TRADE_DATE"))
        if trade_date is None:
            continue
        pe_ttm = _num(row.get("PE_TTM"))
        pb = _num(row.get("PB_MRQ"))
        if pe_ttm is None and pb is None:
            continue
        items.append({
            "tradeDate": trade_date.isoformat(),
            "peTtm": pe_ttm,
            "pb": pb,
            "close": _num(row.get("CLOSE_PRICE")),
        })
    return items


def parse_sina_fx(text: str) -> dict[str, str] | None:
    """Parses ``var hq_str_HKDCNY="11:30:35,0.8502,...,港元人民币,2026-12-04";``.

    Field order of the Sina fx feed: time, bid, ask, prev_close, volume, last,
    high, low, open, name, date. The mid/last value wins; bid and open are only
    fallbacks when the feed leaves the last price empty.
    """
    match = _FX_PATTERN.search(text or "")
    if match is None:
        return None
    parts = [part.strip() for part in match.group(2).split(",")]
    if len(parts) < 9:
        return None

    rate = None
    for index in (5, 1, 8):
        candidate = _decimal(parts[index])
        if candidate is not None and candidate > 0:
            rate = candidate
            break
    if rate is None:
        return None

    return {"rate": format(rate.normalize(), "f"), "asOf": _sina_as_of(parts)}


def ensure_valuation_host(url: str) -> None:
    _ensure_host(url, ALLOWED_VALUATION_HOSTS, "valuation history")


def ensure_fx_host(url: str) -> None:
    _ensure_host(url, ALLOWED_FX_HOSTS, "fx")


def _ensure_host(url: str, allowed: frozenset[str], label: str) -> None:
    host = urlparse(url).hostname or ""
    if host not in allowed:
        raise ValueError(f"{label} url host not allowed: {host}")


def _sina_as_of(parts: list[str]) -> str | None:
    clock, day = parts[0], parts[10] if len(parts) > 10 else ""
    try:
        moment = datetime.strptime(f"{day} {clock}", "%Y-%m-%d %H:%M:%S")
    except ValueError:
        return None
    return moment.replace(tzinfo=SHANGHAI).isoformat(timespec="seconds")


def _shift_years(day: date, years: int) -> date:
    try:
        return day.replace(year=day.year - years)
    except ValueError:  # Feb 29 -> Feb 28
        return day.replace(year=day.year - years, day=28)


def _date_of(value: Any) -> date | None:
    text = str(value or "").strip().split(" ", 1)[0]
    if not text:
        return None
    try:
        return datetime.strptime(text, "%Y-%m-%d").date()
    except ValueError:
        return None


def _num(value: Any) -> str | None:
    number = _decimal(value)
    return None if number is None else format(number, "f")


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
