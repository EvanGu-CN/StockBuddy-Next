"""Tencent daily K-line fallback.

Eastmoney ``push2his`` can drop the connection from some networks
(``RemoteProtocolError``) while Tencent still serves the same forward-adjusted daily
bars. A/H remain separate: the symbol mapping is the one already used for quotes
(``1.600519 -> sh600519``, ``116.00700 -> hk00700``).

Only OHLCV is taken from Tencent; ``amount`` and ``changePct`` are reported as
``None`` because this endpoint does not carry them — never computed or carried over.
"""
from __future__ import annotations

import json
import logging
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
from typing import Any, Awaitable, Callable
from urllib.parse import urlencode, urlparse

import httpx

from providers.tencent_quotes import to_tencent_symbol

logger = logging.getLogger(__name__)

MARKET_CURRENCY = {"A_SHARE": "CNY", "HK_STOCK": "HKD"}

SHANGHAI = timezone(timedelta(hours=8))
TENCENT_KLINE_ENDPOINT = "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get"
ALLOWED_HOSTS = frozenset({"web.ifzq.gtimg.cn"})
DEFAULT_TIMEOUT_SECONDS = 3.0

_RANGE_YEARS = {"1y": 1, "3y": 3, "5y": 5}
# Tencent caps ``count``; 1400 trading days covers a five-year window.
_RANGE_COUNT = {"1y": 320, "3y": 900, "5y": 1400}


def ensure_whitelisted(url: str) -> None:
    host = urlparse(url).hostname or ""
    if host not in ALLOWED_HOSTS:
        raise ValueError(f"host not allowed: {host}")


def build_kline_url(symbol: str, range_key: str) -> str:
    if range_key not in _RANGE_COUNT:
        raise ValueError(f"unsupported kline range: {range_key}")
    query = urlencode({"param": f"{symbol},day,,,{_RANGE_COUNT[range_key]},qfq"})
    return f"{TENCENT_KLINE_ENDPOINT}?{query}"


def _shift_years(day: date, years: int) -> date:
    try:
        return day.replace(year=day.year - years)
    except ValueError:
        # 2 月 29 日回退到 2 月 28 日，避免闰年抛错
        return day.replace(year=day.year - years, day=28)


def _decimal(value: Any) -> Decimal | None:
    text = str(value).strip() if value is not None else ""
    if text in ("", "-", "--"):
        return None
    try:
        return Decimal(text)
    except (InvalidOperation, ValueError):
        return None


def _num(value: Decimal | None) -> str | None:
    """Plain decimal string without exponent and without trailing zeros."""
    if value is None:
        return None
    text = format(value, "f")
    if "." in text:
        text = text.rstrip("0").rstrip(".")
    return text or "0"


def parse_kline_payload(text: str, symbol: str, since: date | None = None) -> list[dict[str, Any]]:
    """Rows are ``date, open, close, high, low, volume`` (qfqday for A, day for HK).

    A row is accepted only when the date is real and every OHLC value is strictly
    positive with ``high >= low``; anything else is dropped instead of repaired.
    """
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("tencent kline payload is not json")
        return []
    data = (document or {}).get("data") or {}
    node = data.get(symbol) or {}
    rows = node.get("qfqday") or node.get("day") or []
    if not isinstance(rows, list):
        return []

    points: list[dict[str, Any]] = []
    for row in rows:
        if not isinstance(row, list) or len(row) < 6:
            continue
        try:
            day = date.fromisoformat(str(row[0]))
        except ValueError:
            continue
        if since is not None and day < since:
            continue
        open_, close_, high, low = (_decimal(row[1]), _decimal(row[2]),
                                    _decimal(row[3]), _decimal(row[4]))
        volume = _decimal(row[5])
        if None in (open_, close_, high, low):
            continue
        if min(open_, close_, high, low) <= 0 or high < low:
            continue
        if volume is not None and volume < 0:
            continue
        points.append({
            "date": day.isoformat(),
            "open": _num(open_),
            "high": _num(high),
            "low": _num(low),
            "close": _num(close_),
            "volume": _num(volume),
            "amount": None,
            "changePct": None,
        })
    return points


class TencentKlineProvider:
    """Fallback daily OHLCV reader (forward adjusted, at most five years)."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None,
                 clock: Callable[[], datetime] | None = None) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))

    async def fetch(self, market: str, secid: str, range_key: str = "1y") -> dict[str, Any]:
        if range_key not in _RANGE_YEARS:
            raise ValueError(f"unsupported kline range: {range_key}")
        symbol = to_tencent_symbol(market, secid)
        now = self._clock()
        url = build_kline_url(symbol, range_key)
        text = await self._get_text(url)
        points = parse_kline_payload(text, symbol, _shift_years(now.date(), _RANGE_YEARS[range_key]))
        return {
            "market": market,
            "secid": secid,
            "currency": MARKET_CURRENCY[market],
            "range": range_key,
            "source": "TENCENT",
            "asOf": now.isoformat(timespec="seconds"),
            "points": points,
            "error": None if points else "kline_unavailable",
        }

    async def _get_text(self, url: str) -> str:
        ensure_whitelisted(url)
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(url, headers={"Referer": "https://gu.qq.com/"})
            response.raise_for_status()
            return response.text


class KlineAggregator:
    """Primary-to-backup K-line failover; a provider outage never invents bars."""

    def __init__(self, primary: Any, backup: Any) -> None:
        self._primary = primary
        self._backup = backup

    async def fetch(self, market: str, secid: str, range_key: str = "1y") -> dict[str, Any]:
        primary_error: Exception | None = None
        try:
            result = await self._primary.fetch(market, secid, range_key)
            if result.get("points"):
                return result
        except Exception as exc:  # noqa: BLE001 - any upstream failure must fall through
            primary_error = exc
            logger.warning("primary kline failed for %s:%s %s: %s", market, secid, range_key, exc)
        try:
            return await self._backup.fetch(market, secid, range_key)
        except Exception:
            if primary_error is not None:
                raise primary_error
            raise
