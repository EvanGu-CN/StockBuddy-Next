"""Market-level index snapshots (A-share indices plus HK / US indices).

Indices are **not** stock entities: they never carry ``(market, secid)`` and are
never validated by :func:`providers.eastmoney.to_eastmoney_secid`. A fixed
whitelist maps our own index code to the eastmoney ``f13.f12`` id, so an index
can never leak into the watchlist / valuation / stock cache key space.

Hard rules (AGENTS.md §3.5, design doc §7):

* host whitelist — only ``push2.eastmoney.com``;
* 3s timeout, at most two attempts (the upstream throttles bursts, so one
  bounded retry keeps a snapshot from being lost to a transient failure);
* a missing field stays ``None`` — never ``0``, never a naive for-fill;
* every number is emitted as a plain decimal string.
"""
from __future__ import annotations

import asyncio
import json
import logging
from datetime import datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
from typing import Any, Awaitable, Callable, Iterable
from urllib.parse import urlencode, urlparse

import httpx

logger = logging.getLogger(__name__)

SHANGHAI = timezone(timedelta(hours=8))

EASTMONEY_INDEX_ENDPOINT = "https://push2.eastmoney.com/api/qt/ulist.np/get"
ALLOWED_HOSTS = frozenset({"push2.eastmoney.com"})

TENCENT_INDEX_ENDPOINT = "https://qt.gtimg.cn/q="
TENCENT_INDEX_HOST = "qt.gtimg.cn"
TENCENT_SOURCE = "TENCENT"

DEFAULT_TIMEOUT_SECONDS = 3.0
MAX_ATTEMPTS = 2
RETRY_BACKOFF_SECONDS = 0.4

SOURCE = "EASTMONEY"

REGION_CN = "CN"
REGION_HK = "HK"
REGION_US = "US"

TENCENT_INDEX_SYMBOLS: dict[str, str] = {
    "000001": "sh000001",
    "399001": "sz399001",
    "399006": "sz399006",
    "000300": "sh000300",
    "000016": "sh000016",
    "000905": "sh000905",
    "000852": "sh000852",
    "HSI": "r_hkHSI",
    "DJIA": "us.DJI",
    "NDX": "usNDX",
    "SPX": "us.INX",
}

# fltt=2 makes eastmoney return already-formatted decimals, so no 10^n scaling.
INDEX_FIELDS = (
    "f2",    # last
    "f3",    # change pct (%)
    "f4",    # change amount
    "f6",    # turnover (amount)
    "f12",   # code
    "f13",   # market id (1 SSE / 0 SZSE / 100 HK+US indices)
    "f14",   # name
    "f15",   # high
    "f16",   # low
    "f17",   # open
    "f18",   # prev close
    "f124",  # quote timestamp (epoch seconds)
)

_MISSING_TOKENS = ("", "-", "--", "None", "null")

INDEX_WHITELIST: dict[str, dict[str, str]] = {
    "000001": {"emSecid": "1.000001", "region": REGION_CN, "name": "上证指数", "currency": "CNY"},
    "399001": {"emSecid": "0.399001", "region": REGION_CN, "name": "深证成指", "currency": "CNY"},
    "399006": {"emSecid": "0.399006", "region": REGION_CN, "name": "创业板指", "currency": "CNY"},
    "000300": {"emSecid": "1.000300", "region": REGION_CN, "name": "沪深300", "currency": "CNY"},
    "000016": {"emSecid": "1.000016", "region": REGION_CN, "name": "上证50", "currency": "CNY"},
    "000905": {"emSecid": "1.000905", "region": REGION_CN, "name": "中证500", "currency": "CNY"},
    "000852": {"emSecid": "1.000852", "region": REGION_CN, "name": "中证1000", "currency": "CNY"},
    "HSI": {"emSecid": "100.HSI", "region": REGION_HK, "name": "恒生指数", "currency": "HKD"},
    "DJIA": {"emSecid": "100.DJIA", "region": REGION_US, "name": "道琼斯", "currency": "USD"},
    "NDX": {"emSecid": "100.NDX", "region": REGION_US, "name": "纳斯达克", "currency": "USD"},
    "SPX": {"emSecid": "100.SPX", "region": REGION_US, "name": "标普500", "currency": "USD"},
}


def to_index_code(code: str) -> str:
    """Validate an index code against the whitelist (never a stock secid)."""
    normalized = (code or "").strip().upper()
    if normalized not in INDEX_WHITELIST:
        raise ValueError(f"unsupported index code: {code}")
    return normalized


def build_index_url(secids: list[str]) -> str:
    query = urlencode({
        "fltt": "2",
        "invt": "2",
        "fields": ",".join(INDEX_FIELDS),
        "secids": ",".join(secids),
    })
    return f"{EASTMONEY_INDEX_ENDPOINT}?{query}"


def ensure_index_host(url: str) -> None:
    host = urlparse(url).hostname or ""
    if host not in ALLOWED_HOSTS:
        raise ValueError(f"index quote url host not allowed: {host}")


def parse_index_payload(text: str) -> dict[str, dict[str, Any]]:
    """Return rows keyed by ``f13.f12`` (e.g. ``1.000001``)."""
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("eastmoney index payload is not json")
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
        rows[f"{market_id}.{code}"] = {
            "name": entry.get("f14") or None,
            "last": entry.get("f2"),
            "changePct": entry.get("f3"),
            "change": entry.get("f4"),
            "turnover": entry.get("f6"),
            "high": entry.get("f15"),
            "low": entry.get("f16"),
            "open": entry.get("f17"),
            "prevClose": entry.get("f18"),
            "epoch": entry.get("f124"),
        }
    return rows


class EastmoneyIndexProvider:
    """Batch index snapshot reader against the eastmoney ``ulist.np`` endpoint."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None,
                 clock: Callable[[], datetime] | None = None,
                 sleep: Callable[[float], Awaitable[None]] | None = None) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get  # injectable for tests
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))
        self._sleep = sleep or asyncio.sleep

    async def fetch(self, codes: Iterable[str] | None = None) -> dict[str, Any]:
        selected = [to_index_code(code) for code in (codes or INDEX_WHITELIST)]
        now = self._clock()
        try:
            text = await self._get_text(build_index_url([INDEX_WHITELIST[c]["emSecid"] for c in selected]))
        except Exception as exc:  # an upstream outage degrades, it never raises
            logger.warning("index snapshot failed: %s", exc)
            return self._payload(selected, now, {}, "index_quote_unavailable")

        rows = parse_index_payload(text)
        return self._payload(selected, now, rows,
                            None if any(_priced(rows, code) for code in selected) else "index_quote_unavailable")

    def _payload(self, codes: list[str], now: datetime, rows: dict[str, dict[str, Any]],
                 error: str | None) -> dict[str, Any]:
        items = [self._to_item(code, rows, now) for code in codes]
        as_of = [item["asOf"] for item in items if item["asOf"] is not None]
        return {
            "source": SOURCE,
            "fetchedAt": now.isoformat(timespec="seconds"),
            "asOf": max(as_of) if as_of else None,
            "items": items,
            "error": error,
        }

    @staticmethod
    def _to_item(code: str, rows: dict[str, dict[str, Any]], now: datetime) -> dict[str, Any]:
        meta = INDEX_WHITELIST[code]
        row = rows.get(meta["emSecid"])
        if row is None:
            return {"code": code, "emSecid": meta["emSecid"], "region": meta["region"],
                    "name": meta["name"], "currency": meta["currency"],
                    "last": None, "change": None, "changePct": None, "turnover": None,
                    "open": None, "high": None, "low": None, "prevClose": None,
                    "asOf": None, "error": "index_quote_not_found"}
        return {
            "code": code,
            "emSecid": meta["emSecid"],
            "region": meta["region"],
            # the upstream name wins when present; the whitelist is the fallback label
            "name": row.get("name") or meta["name"],
            "currency": meta["currency"],
            "last": _num(row.get("last")),
            "change": _num(row.get("change")),
            "changePct": _num(row.get("changePct")),
            "turnover": _num(row.get("turnover")),
            "open": _num(row.get("open")),
            "high": _num(row.get("high")),
            "low": _num(row.get("low")),
            "prevClose": _num(row.get("prevClose")),
            "asOf": _epoch_to_iso(row.get("epoch")),
            "error": None if _num(row.get("last")) is not None else "index_quote_unavailable",
        }

    async def _get_text(self, url: str) -> str:
        ensure_index_host(url)
        last_error: Exception | None = None
        for attempt in range(1, MAX_ATTEMPTS + 1):
            try:
                return await self._single_get(url)
            except Exception as exc:  # upstream throttles bursts; one bounded retry
                last_error = exc
                logger.debug("index snapshot attempt %s failed: %s", attempt, exc)
                if attempt < MAX_ATTEMPTS:
                    await self._sleep(RETRY_BACKOFF_SECONDS)
        raise last_error if last_error is not None else RuntimeError("index snapshot failed")

    async def _single_get(self, url: str) -> str:
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(url, headers={
                "Referer": "https://quote.eastmoney.com/",
                "User-Agent": "Mozilla/5.0",
            })
            response.raise_for_status()
            return response.text


def _priced(rows: dict[str, dict[str, Any]], code: str) -> bool:
    row = rows.get(INDEX_WHITELIST[code]["emSecid"])
    return row is not None and _num(row.get("last")) is not None


def _epoch_to_iso(value: Any) -> str | None:
    seconds = _decimal(value)
    if seconds is None or seconds <= 0:
        return None
    try:
        return datetime.fromtimestamp(int(seconds), tz=SHANGHAI).isoformat(timespec="seconds")
    except (OverflowError, OSError, ValueError):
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


def _ensure_host(url: str, allowed: frozenset[str]) -> None:
    host = urlparse(url).hostname or ""
    if host not in allowed:
        raise ValueError(f"index quote url host not allowed: {host}")


def _parse_tencent_time(raw: str, region: str) -> str | None:
    text = (raw or "").strip()
    if not text or text in _MISSING_TOKENS:
        return None
    if region == REGION_CN:
        digits = "".join(ch for ch in text if ch.isdigit())
        if len(digits) == 14:
            try:
                return datetime.strptime(digits, "%Y%m%d%H%M%S").replace(tzinfo=SHANGHAI).isoformat(timespec="seconds")
            except ValueError:
                return None
    if region == REGION_HK:
        for fmt in ("%Y/%m/%d %H:%M:%S", "%Y-%m-%d %H:%M:%S"):
            try:
                return datetime.strptime(text, fmt).replace(tzinfo=SHANGHAI).isoformat(timespec="seconds")
            except ValueError:
                continue
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y/%m/%d %H:%M:%S"):
        try:
            return datetime.strptime(text, fmt).isoformat(timespec="seconds")
        except ValueError:
            continue
    return None


def _parse_tencent_turnover(fields: list[str], region: str) -> str | None:
    if region == REGION_US:
        return None
    if region == REGION_CN and len(fields) > 35 and "/" in fields[35]:
        parts = fields[35].split("/")
        if len(parts) >= 3:
            yuan = _decimal(parts[2])
            if yuan is not None and yuan > 0:
                return format(yuan, "f")
    if len(fields) > 37:
        wan = _decimal(fields[37])
        if wan is not None and wan >= 0:
            return format(wan * Decimal("10000"), "f")
    return None


def parse_tencent_index_payload(text: str) -> dict[str, dict[str, Any]]:
    """Parse ``qt.gtimg.cn`` index response lines keyed by symbol (e.g. ``sh000001``)."""
    rows: dict[str, dict[str, Any]] = {}
    for raw_line in (text or "").splitlines():
        for token in raw_line.split(";"):
            token = token.strip()
            if "=" not in token:
                continue
            sym_part, _, body = token.partition("=")
            symbol = sym_part.strip()
            if symbol.startswith("v_"):
                symbol = symbol[2:]
            payload = body.strip().strip('"')
            if not payload:
                continue
            fields = payload.split("~")
            if len(fields) < 35:
                continue
            rows[symbol] = {
                "name": (fields[1] or "").strip() or None,
                "last": fields[3],
                "prevClose": fields[4],
                "open": fields[5],
                "time": fields[30] if len(fields) > 30 else "",
                "change": fields[31] if len(fields) > 31 else "",
                "changePct": fields[32] if len(fields) > 32 else "",
                "high": fields[33] if len(fields) > 33 else "",
                "low": fields[34] if len(fields) > 34 else "",
                "fields": fields,
            }
    return rows


class TencentIndexProvider:
    """Primary batch index snapshot reader via Tencent ``qt.gtimg.cn``."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None,
                 clock: Callable[[], datetime] | None = None,
                 sleep: Callable[[float], Awaitable[None]] | None = None) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))
        self._sleep = sleep or asyncio.sleep

    async def fetch(self, codes: Iterable[str] | None = None) -> dict[str, Any]:
        selected = [to_index_code(code) for code in (codes or INDEX_WHITELIST)]
        now = self._clock()
        symbols = [TENCENT_INDEX_SYMBOLS[c] for c in selected]
        url = TENCENT_INDEX_ENDPOINT + ",".join(symbols)
        try:
            text = await self._get_text(url)
        except Exception as exc:
            logger.warning("tencent index snapshot failed: %s", exc)
            return self._payload(selected, now, {}, "index_quote_unavailable")

        rows = parse_tencent_index_payload(text)
        has_any = any(
            (sym := TENCENT_INDEX_SYMBOLS[c]) in rows and _num(rows[sym].get("last")) is not None
            for c in selected
        )
        return self._payload(selected, now, rows, None if has_any else "index_quote_unavailable")

    def _payload(self, codes: list[str], now: datetime, rows: dict[str, dict[str, Any]],
                 error: str | None) -> dict[str, Any]:
        items = [self._to_item(code, rows) for code in codes]
        as_of = [item["asOf"] for item in items if item["asOf"] is not None]
        return {
            "source": TENCENT_SOURCE,
            "fetchedAt": now.isoformat(timespec="seconds"),
            "asOf": max(as_of) if as_of else None,
            "items": items,
            "error": error,
        }

    @staticmethod
    def _to_item(code: str, rows: dict[str, dict[str, Any]]) -> dict[str, Any]:
        meta = INDEX_WHITELIST[code]
        row = rows.get(TENCENT_INDEX_SYMBOLS[code])
        if row is None:
            return {"code": code, "emSecid": meta["emSecid"], "region": meta["region"],
                    "name": meta["name"], "currency": meta["currency"],
                    "last": None, "change": None, "changePct": None, "turnover": None,
                    "open": None, "high": None, "low": None, "prevClose": None,
                    "asOf": None, "error": "index_quote_not_found"}
        last = _num(row.get("last"))
        return {
            "code": code,
            "emSecid": meta["emSecid"],
            "region": meta["region"],
            "name": row.get("name") or meta["name"],
            "currency": meta["currency"],
            "last": last,
            "change": _num(row.get("change")),
            "changePct": _num(row.get("changePct")),
            "turnover": _parse_tencent_turnover(row.get("fields") or [], meta["region"]),
            "open": _num(row.get("open")),
            "high": _num(row.get("high")),
            "low": _num(row.get("low")),
            "prevClose": _num(row.get("prevClose")),
            "asOf": _parse_tencent_time(str(row.get("time") or ""), meta["region"]),
            "error": None if last is not None else "index_quote_unavailable",
        }

    async def _get_text(self, url: str) -> str:
        _ensure_host(url, frozenset({TENCENT_INDEX_HOST}))
        last_error: Exception | None = None
        for attempt in range(1, MAX_ATTEMPTS + 1):
            try:
                return await self._single_get(url)
            except Exception as exc:
                last_error = exc
                logger.debug("tencent index attempt %s failed: %s", attempt, exc)
                if attempt < MAX_ATTEMPTS:
                    await self._sleep(RETRY_BACKOFF_SECONDS)
        raise last_error if last_error is not None else RuntimeError("tencent index snapshot failed")

    async def _single_get(self, url: str) -> str:
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(url, headers={
                "Referer": "https://gu.qq.com/",
                "User-Agent": "Mozilla/5.0",
            })
            response.raise_for_status()
            return response.text


class MarketIndexAggregator:
    """Primary -> backup index snapshot aggregator with per-code gap fill."""

    def __init__(self, primary: Any, backup: Any) -> None:
        self._primary = primary
        self._backup = backup

    async def fetch(self, codes: Iterable[str] | None = None) -> dict[str, Any]:
        selected = [to_index_code(code) for code in (codes or INDEX_WHITELIST)]
        primary_res = await self._primary.fetch(selected)
        primary_items = list(primary_res.get("items") or [])
        missing = [item["code"] for item in primary_items if item.get("last") is None]
        if not missing:
            return primary_res

        backup_res = await self._backup.fetch(missing)
        backup_by_code = {
            item["code"]: item for item in (backup_res.get("items") or []) if item.get("last") is not None
        }
        if not backup_by_code:
            return primary_res

        merged = [backup_by_code.get(item["code"], item) for item in primary_items]
        primary_priced = sum(1 for item in primary_items if item.get("last") is not None)
        as_of_list = [item["asOf"] for item in merged if item.get("asOf") is not None]
        return {
            "source": primary_res.get("source") if primary_priced > 0 else backup_res.get("source"),
            "fetchedAt": primary_res.get("fetchedAt") or backup_res.get("fetchedAt"),
            "asOf": max(as_of_list) if as_of_list else None,
            "items": merged,
            "error": None if any(item.get("last") is not None for item in merged) else "index_quote_unavailable",
        }
