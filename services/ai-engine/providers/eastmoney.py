"""Eastmoney (东方财富) backup real-time quote, daily K-line and symbol lookup adapter.

The quote reader is used only when the primary Tencent snapshot source fails or
returns no value for an entity. Hard rules (see AGENTS.md / design doc §4.3):

* URL whitelist: only the documented eastmoney hosts may be called;
* 3s timeout, single attempt per request (the failover chain owns retries);
* missing fields stay ``None`` — never ``0``, never a naive for-fill;
* A-share and HK entities keep their own ``(market, secid)`` identity and are
  never merged, even when the same company is listed in both markets.

Eastmoney ``secids`` already look like ``1.601318`` / ``116.00700`` which is the
exact same shape we store, so ``secid`` is passed through after validation.

The symbol lookup is deliberately narrow: only real A-share / HK stocks survive.
ETFs, LOFs, convertible bonds, funds, indices and US listings are dropped, so a
keyword such as ``中国平安`` yields the two independent candidates
``A_SHARE:1.601318`` and ``HK_STOCK:116.02318`` — never a merged entity.
"""
from __future__ import annotations

import json
import logging
import re
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
from typing import Any, Awaitable, Callable, Iterable
from urllib.parse import urlencode, urlparse

import httpx

logger = logging.getLogger(__name__)

MARKET_A_SHARE = "A_SHARE"
MARKET_HK_STOCK = "HK_STOCK"

SHANGHAI = timezone(timedelta(hours=8))

EASTMONEY_QUOTE_ENDPOINT = "https://push2.eastmoney.com/api/qt/ulist.np/get"
EASTMONEY_KLINE_ENDPOINT = "https://push2his.eastmoney.com/api/qt/stock/kline/get"
EASTMONEY_SUGGEST_ENDPOINT = "https://searchapi.eastmoney.com/api/suggest/get"

ALLOWED_QUOTE_HOSTS = frozenset({"push2.eastmoney.com"})
ALLOWED_KLINE_HOSTS = frozenset({"push2his.eastmoney.com"})
ALLOWED_SUGGEST_HOSTS = frozenset({"searchapi.eastmoney.com"})
ALLOWED_HOSTS = ALLOWED_QUOTE_HOSTS | ALLOWED_KLINE_HOSTS | ALLOWED_SUGGEST_HOSTS

DEFAULT_TIMEOUT_SECONDS = 3.0

# fltt=2 makes eastmoney return already-formatted decimals, so no 10^n scaling.
QUOTE_FIELDS = (
    "f2",   # last price
    "f3",   # change pct (%)
    "f4",   # change amount
    "f8",   # turnover rate (%)
    "f9",   # PE (dynamic)
    "f12",  # code
    "f13",  # market id (1 SSE / 0 SZSE+BSE / 116 HKEX)
    "f14",  # name
    "f15",  # high
    "f16",  # low
    "f17",  # open
    "f18",  # prev close
    "f20",  # total market cap
    "f21",  # float market cap
    "f23",  # PB
    "f40",  # dividend yield (%)
)

_A_SHARE_SECID_PREFIXES = ("0", "1", "2")
_HK_SECID_PREFIX = "116"


class EastmoneyQuoteProvider:
    """Batch quote reader against the eastmoney ``ulist.np`` endpoint."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None) -> None:
        self._timeout = timeout_seconds
        # injectable for tests; when None a real httpx client is used
        self.http_get = http_get

    async def fetch(self, items: Iterable[dict[str, str]]) -> list[dict[str, Any]]:
        items = list(items)
        if not items:
            return []

        secids = [to_eastmoney_secid(item["market"], item["secid"]) for item in items]
        url = build_quote_url(secids)
        text = await self._get_text(url)
        payload = _parse_payload(text)
        return [self._to_item(item, payload) for item in items]

    async def _get_text(self, url: str) -> str:
        ensure_whitelisted(url)
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(url, headers={"Referer": "https://quote.eastmoney.com/"})
            response.raise_for_status()
            return response.text

    @staticmethod
    def _to_item(item: dict[str, str], payload: dict[str, dict[str, Any]]) -> dict[str, Any]:
        market, secid = item["market"], item["secid"]
        currency = currency_of(market)
        row = payload.get(secid)
        if row is None:
            return {"market": market, "secid": secid, "currency": currency,
                    "error": "quote_not_found"}
        result: dict[str, Any] = {
            "market": market,
            "secid": secid,
            "currency": currency,
            "name": row.get("name"),
            "price": _decimal(row.get("last")),
            "prev_close": _decimal(row.get("prev_close")),
            "open": _decimal(row.get("open")),
            "high": _decimal(row.get("high")),
            "low": _decimal(row.get("low")),
            "change": _decimal(row.get("change")),
            "change_pct": _decimal(row.get("change_pct")),
            "pe": _decimal(row.get("pe")),
            "pb": _decimal(row.get("pb")),
            "market_cap": _decimal(row.get("market_cap")),
            "float_market_cap": _decimal(row.get("float_market_cap")),
            "dividend_yield": _decimal(row.get("dividend_yield")),
            "turnover_rate": _decimal(row.get("turnover_rate")),
        }
        if result["price"] is None:
            result["error"] = "quote_unavailable"
        return result


def to_eastmoney_secid(market: str, secid: str) -> str:
    """Validate and return the eastmoney secid (identical to our own format)."""
    if not secid or "." not in secid:
        raise ValueError(f"invalid secid: {secid}")
    prefix, code = secid.split(".", 1)
    if market == MARKET_A_SHARE:
        if prefix not in _A_SHARE_SECID_PREFIXES or len(code) != 6 or not code.isdigit():
            raise ValueError(f"invalid A-share secid: {secid}")
        return f"{prefix}.{code}"
    if market == MARKET_HK_STOCK:
        if prefix != _HK_SECID_PREFIX or len(code) != 5 or not code.isdigit():
            raise ValueError(f"invalid HK secid: {secid}")
        return f"{prefix}.{code}"
    raise ValueError(f"unsupported market: {market}")


def currency_of(market: str) -> str:
    if market == MARKET_A_SHARE:
        return "CNY"
    if market == MARKET_HK_STOCK:
        return "HKD"
    raise ValueError(f"unsupported market: {market}")


def build_quote_url(secids: list[str]) -> str:
    query = urlencode({
        "fltt": "2",
        "invt": "2",
        "fields": ",".join(QUOTE_FIELDS),
        "secids": ",".join(secids),
    })
    return f"{EASTMONEY_QUOTE_ENDPOINT}?{query}"


def ensure_whitelisted(url: str) -> None:
    host = urlparse(url).hostname or ""
    if host not in ALLOWED_HOSTS:
        raise ValueError(f"eastmoney url host not allowed: {host}")


def _decimal(value: Any) -> Decimal | None:
    """Missing markers ('-', '', None) stay ``None``; never coerced to zero."""
    if value is None:
        return None
    if isinstance(value, Decimal):
        return value
    text = str(value).strip()
    if text in ("", "-", "--", "None"):
        return None
    try:
        return Decimal(text)
    except InvalidOperation:
        return None


def _parse_payload(text: str) -> dict[str, dict[str, Any]]:
    """Return rows keyed by ``market.code`` (e.g. ``1.601318``)."""
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("eastmoney payload is not json")
        return {}

    data = (document or {}).get("data") or {}
    diff = data.get("diff") or []
    if isinstance(diff, dict):  # eastmoney sometimes returns {"0": {...}}
        diff = list(diff.values())

    rows: dict[str, dict[str, Any]] = {}
    for entry in diff:
        if not isinstance(entry, dict):
            continue
        code = str(entry.get("f12") or "").strip()
        market_id = str(entry.get("f13") or "").strip()
        if not code or not market_id:
            continue
        key = f"{market_id}.{code}"
        rows[key] = {
            "name": entry.get("f14") or None,
            "last": entry.get("f2"),
            "change_pct": entry.get("f3"),
            "change": entry.get("f4"),
            "turnover_rate": entry.get("f8"),
            "pe": entry.get("f9"),
            "high": entry.get("f15"),
            "low": entry.get("f16"),
            "open": entry.get("f17"),
            "prev_close": entry.get("f18"),
            "market_cap": entry.get("f20"),
            "float_market_cap": entry.get("f21"),
            "pb": entry.get("f23"),
            "dividend_yield": entry.get("f40"),
        }
    return rows


# --------------------------------------------------------------------------- #
# Daily K-line
# --------------------------------------------------------------------------- #
KLINE_RANGE_YEARS = {"1y": 1, "3y": 3, "5y": 5}
KLINE_FIELDS_1 = "f1,f2,f3,f4,f5,f6"
KLINE_FIELDS_2 = "f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61"
# A-share stock code shapes only: 600/601/603/605, 688/689, 000/001/002/003,
# 300/301, and Beijing 43x/83x/87x/92x. ETFs (51x/56x/58x/159x), convertible
# bonds (110x/113x/123x/127x/128x) and funds are dropped structurally.
_A_SHARE_STOCK_CODE = re.compile(
    r"^(?:60[0135]\d{3}|68[89]\d{3}|00[0123]\d{3}|30[01]\d{3}|(?:43|83|87|92)\d{4})$"
)
_HK_STOCK_CODE = re.compile(r"^\d{5}$")
_EXCLUDED_TYPE_TOKENS = ("ETF", "LOF", "基金", "债", "指数", "期货", "美股", "美元", "认购", "认沽")
_EXCLUDED_NAME_TOKENS = ("ETF", "LOF", "基金", "转债", "指数", "期货", "认购", "认沽")
SUGGEST_TOKEN = "D43BF722C8E33BDC906FB84D85E326E8"


class EastmoneyKlineProvider:
    """Daily OHLCV reader (``klt=101``, forward-adjusted) for 1y / 3y / 5y windows."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None,
                 clock: Callable[[], datetime] | None = None) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))

    async def fetch(self, market: str, secid: str, range_key: str = "1y") -> dict[str, Any]:
        em_secid = to_eastmoney_secid(market, secid)
        if range_key not in KLINE_RANGE_YEARS:
            raise ValueError(f"unsupported kline range: {range_key}")

        now = self._clock()
        url = build_kline_url(em_secid, range_key, now.date())
        text = await self._get_text(url)
        points = parse_kline_payload(text)
        return {
            "market": market,
            "secid": secid,
            "currency": currency_of(market),
            "range": range_key,
            "source": "EASTMONEY",
            "asOf": now.isoformat(timespec="seconds"),
            "points": points,
            "error": None if points else "kline_unavailable",
        }

    async def _get_text(self, url: str) -> str:
        ensure_whitelisted(url)
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(url, headers={"Referer": "https://quote.eastmoney.com/"})
            response.raise_for_status()
            return response.text


def build_kline_url(secid: str, range_key: str, today: date) -> str:
    """``beg`` is derived from the calendar window; ``end`` stays open so today is kept."""
    years = KLINE_RANGE_YEARS[range_key]
    query = urlencode({
        "secid": secid,
        "klt": "101",
        "fqt": "1",
        "beg": _shift_years(today, years).strftime("%Y%m%d"),
        "end": "20500101",
        "lmt": "1000000",
        "fields1": KLINE_FIELDS_1,
        "fields2": KLINE_FIELDS_2,
    })
    return f"{EASTMONEY_KLINE_ENDPOINT}?{query}"


def parse_kline_payload(text: str) -> list[dict[str, Any]]:
    """Rows are ``date,open,close,high,low,volume,amount,amplitude,changePct,change,turnover``.

    A row is only accepted when the date is a real ``yyyy-MM-dd`` and every OHLC
    value is strictly positive with ``high >= low``. Anything else is dropped —
    a broken bar is never repaired with zeros.
    """
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("eastmoney kline payload is not json")
        return []

    data = (document or {}).get("data") or {}
    klines = data.get("klines") or []
    if not isinstance(klines, list):
        return []

    points: list[dict[str, Any]] = []
    for line in klines:
        parts = str(line).split(",")
        if len(parts) < 7:
            continue
        day = _iso_date(parts[0])
        if day is None:
            continue
        open_, close_, high, low = (_decimal(parts[1]), _decimal(parts[2]),
                                    _decimal(parts[3]), _decimal(parts[4]))
        volume, amount = _decimal(parts[5]), _decimal(parts[6])
        change_pct = _decimal(parts[8]) if len(parts) > 8 else None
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
            "amount": _num(amount),
            "changePct": _num(change_pct),
        })
    return points


# --------------------------------------------------------------------------- #
# Keyword symbol lookup
# --------------------------------------------------------------------------- #
class EastmoneyResolveProvider:
    """Keyword -> A-share / HK candidates, strictly filtered to real stocks."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get

    async def search(self, keyword: str, limit: int = 10) -> list[dict[str, Any]]:
        query = (keyword or "").strip()
        if not query:
            return []
        capped = max(1, min(int(limit), 20))
        url = build_suggest_url(query, capped)
        text = await self._get_text(url)
        return parse_suggest_payload(text, capped)

    async def _get_text(self, url: str) -> str:
        ensure_whitelisted(url)
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(url, headers={"Referer": "https://quote.eastmoney.com/"})
            response.raise_for_status()
            return response.text


def build_suggest_url(keyword: str, limit: int) -> str:
    query = urlencode({
        "input": keyword,
        "type": "14",
        "token": SUGGEST_TOKEN,
        "count": str(max(limit * 2, 20)),
    })
    return f"{EASTMONEY_SUGGEST_ENDPOINT}?{query}"


def parse_suggest_payload(text: str, limit: int = 10) -> list[dict[str, Any]]:
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("eastmoney suggest payload is not json")
        return []

    table = (document or {}).get("QuotationCodeTable") or {}
    rows = table.get("Data") or []
    if not isinstance(rows, list):
        return []

    results: list[dict[str, Any]] = []
    seen: set[str] = set()
    for entry in rows:
        candidate = _candidate_of(entry)
        if candidate is None:
            continue
        key = f"{candidate['market']}:{candidate['secid']}"
        if key in seen:
            continue
        seen.add(key)
        results.append(candidate)
        if len(results) >= limit:
            break
    return results


def _candidate_of(entry: Any) -> dict[str, Any] | None:
    if not isinstance(entry, dict):
        return None
    quote_id = str(entry.get("QuoteID") or "").strip()
    name = str(entry.get("Name") or "").strip()
    type_name = str(entry.get("SecurityTypeName") or "").strip()
    if not quote_id or not name or "." not in quote_id:
        return None

    prefix, code = quote_id.split(".", 1)
    if prefix in _A_SHARE_SECID_PREFIXES:
        market = MARKET_A_SHARE
    elif prefix == _HK_SECID_PREFIX:
        market = MARKET_HK_STOCK
    else:
        return None

    try:
        secid = to_eastmoney_secid(market, quote_id)
    except ValueError:
        return None

    if market == MARKET_A_SHARE and not _A_SHARE_STOCK_CODE.match(code):
        return None
    if market == MARKET_HK_STOCK and not _HK_STOCK_CODE.match(code):
        return None
    # HK dual-counter RMB listings ("中国平安-R") are a separate currency counter; this
    # system only models HKD for HK_STOCK, so they are dropped instead of mislabelled.
    if market == MARKET_HK_STOCK and name.upper().endswith("-R"):
        return None
    if _contains_token(type_name, _EXCLUDED_TYPE_TOKENS) or _contains_token(name, _EXCLUDED_NAME_TOKENS):
        return None

    return {
        "market": market,
        "secid": secid,
        "name": name,
        "currency": currency_of(market),
        "board": type_name or None,
    }


def _contains_token(text: str, tokens: Iterable[str]) -> bool:
    upper = text.upper()
    return any(token in upper for token in tokens)


def _shift_years(day: date, years: int) -> date:
    try:
        return day.replace(year=day.year - years)
    except ValueError:  # Feb 29 -> Feb 28
        return day.replace(year=day.year - years, day=28)


def _iso_date(value: Any) -> date | None:
    text = str(value or "").strip()
    try:
        return datetime.strptime(text, "%Y-%m-%d").date()
    except ValueError:
        return None


def _num(value: Decimal | None) -> str | None:
    if value is None:
        return None
    if not value.is_finite():
        return None
    return format(value, "f")
