"""Daily index valuation series from the China Securities Index (csindex) site.

The only valuation field the free endpoint exposes is named ``peg``; the value
range looks like a rolling P/E but the semantics are not officially documented,
so the field name is kept verbatim and no P/B is derived. Percentiles are **not**
computed here — the Java side owns every deterministic calculation (BigDecimal).

Hard rules:

* host whitelist — only ``www.csindex.com.cn``;
* 3s timeout, at most two attempts;
* an index without a series (e.g. ``399006``) returns an empty ``items`` list
  plus ``error="index_valuation_unavailable"`` — never a guessed series;
* a missing point stays ``None`` and every number is a plain decimal string.
"""
from __future__ import annotations

import asyncio
import json
import logging
import re
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
from typing import Any, Awaitable, Callable
from urllib.parse import urlencode, urlparse

import httpx

logger = logging.getLogger(__name__)

SHANGHAI = timezone(timedelta(hours=8))

CSINDEX_PERF_ENDPOINT = "https://www.csindex.com.cn/csindex-home/perf/index-perf"
ALLOWED_HOSTS = frozenset({"www.csindex.com.cn"})

DEFAULT_TIMEOUT_SECONDS = 3.0
MAX_ATTEMPTS = 2
RETRY_BACKOFF_SECONDS = 0.4
DEFAULT_YEARS = 5
MAX_YEARS = 10

SOURCE = "CSINDEX"
INDEX_CODE_PATTERN = re.compile(r"^\d{6}$")
_MISSING_TOKENS = ("", "-", "--", "None", "null")


def to_csindex_code(index_code: str) -> str:
    """Structural validation only — the Java catalog decides which codes are asked for."""
    code = (index_code or "").strip()
    if not INDEX_CODE_PATTERN.match(code):
        raise ValueError(f"invalid index code: {index_code}")
    return code


def build_perf_url(index_code: str, start: date, end: date) -> str:
    query = urlencode({
        "indexCode": index_code,
        "startDate": start.strftime("%Y%m%d"),
        "endDate": end.strftime("%Y%m%d"),
    })
    return f"{CSINDEX_PERF_ENDPOINT}?{query}"


def ensure_csindex_host(url: str) -> None:
    host = urlparse(url).hostname or ""
    if host not in ALLOWED_HOSTS:
        raise ValueError(f"index valuation url host not allowed: {host}")


def parse_perf_payload(text: str) -> list[dict[str, Any]]:
    """Rows without a usable trade date are dropped; ``peg`` may stay ``None``."""
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("csindex payload is not json")
        return []

    rows = (document or {}).get("data") or []
    if not isinstance(rows, list):
        return []

    items: list[dict[str, Any]] = []
    seen: set[str] = set()
    for row in rows:
        if not isinstance(row, dict):
            continue
        trade_date = _date_of(row.get("tradeDate"))
        if trade_date is None:
            continue
        iso = trade_date.isoformat()
        if iso in seen:
            continue
        seen.add(iso)
        items.append({
            "tradeDate": iso,
            "close": _num(row.get("close")),
            "peg": _num(row.get("peg")),
            "changePct": _num(row.get("changePct")),
            "tradingValue": _num(row.get("tradingValue")),
        })
    items.sort(key=lambda item: item["tradeDate"], reverse=True)
    return items


class CsIndexValuationProvider:
    """Daily ``peg`` / close series for one index code."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None,
                 clock: Callable[[], datetime] | None = None,
                 sleep: Callable[[float], Awaitable[None]] | None = None) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get  # injectable for tests
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))
        self._sleep = sleep or asyncio.sleep

    async def fetch(self, index_code: str, years: int = DEFAULT_YEARS) -> dict[str, Any]:
        code = to_csindex_code(index_code)
        window = max(1, min(int(years or DEFAULT_YEARS), MAX_YEARS))
        now = self._clock()
        start = _shift_years(now.date(), window)

        try:
            text = await self._get_text(build_perf_url(code, start, now.date()))
        except Exception as exc:  # an upstream outage degrades, it never raises
            logger.warning("index valuation failed for %s: %s", code, exc)
            return self._payload(code, window, now, [], "index_valuation_unavailable")

        items = parse_perf_payload(text)
        return self._payload(code, window, now, items,
                            None if items else "index_valuation_unavailable")

    @staticmethod
    def _payload(code: str, years: int, now: datetime, items: list[dict[str, Any]],
                 error: str | None) -> dict[str, Any]:
        return {
            "source": SOURCE,
            "fetchedAt": now.isoformat(timespec="seconds"),
            "indexCode": code,
            "years": years,
            "items": items,
            "error": error,
        }

    async def _get_text(self, url: str) -> str:
        ensure_csindex_host(url)
        last_error: Exception | None = None
        for attempt in range(1, MAX_ATTEMPTS + 1):
            try:
                return await self._single_get(url)
            except Exception as exc:
                last_error = exc
                logger.debug("index valuation attempt %s failed: %s", attempt, exc)
                if attempt < MAX_ATTEMPTS:
                    await self._sleep(RETRY_BACKOFF_SECONDS)
        raise last_error if last_error is not None else RuntimeError("index valuation failed")

    async def _single_get(self, url: str) -> str:
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(url, headers={
                "Referer": "https://www.csindex.com.cn/",
                "User-Agent": "Mozilla/5.0",
            })
            response.raise_for_status()
            return response.text


def _shift_years(day: date, years: int) -> date:
    try:
        return day.replace(year=day.year - years)
    except ValueError:  # Feb 29 -> Feb 28
        return day.replace(year=day.year - years, day=28)


def _date_of(value: Any) -> date | None:
    text = str(value or "").strip()
    for fmt in ("%Y%m%d", "%Y-%m-%d"):
        try:
            return datetime.strptime(text, fmt).date()
        except ValueError:
            continue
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
