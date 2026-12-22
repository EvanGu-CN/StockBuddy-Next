"""Industry board snapshot: top gainers, top losers and top main-capital inflow.

Boards come from the eastmoney ``clist`` endpoint with ``fs=m:90+t:2``. Only
entries whose ``f13`` is ``90`` (board market id) are accepted, so a board row
can never be mistaken for a stock entity.

Three sorted requests are used instead of paging the whole board list: the
server caps ``pz`` and the upstream throttles bursts, so the page only needs the
extremes it actually renders.
"""
from __future__ import annotations

import asyncio
import json
import logging
from datetime import datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
from typing import Any, Awaitable, Callable
from urllib.parse import urlencode, urlparse

import httpx

logger = logging.getLogger(__name__)

SHANGHAI = timezone(timedelta(hours=8))

CLIST_ENDPOINT = "https://push2.eastmoney.com/api/qt/clist/get"
ALLOWED_HOSTS = frozenset({"push2.eastmoney.com"})

SINA_SECTOR_ENDPOINT = "https://vip.stock.finance.sina.com.cn/quotes_service/api/json_v2.php/MoneyFlow.ssl_bkzj_bk"
SINA_SECTOR_HOST = "vip.stock.finance.sina.com.cn"
SINA_SOURCE = "SINA"

DEFAULT_TIMEOUT_SECONDS = 3.0
MAX_ATTEMPTS = 2
RETRY_BACKOFF_SECONDS = 0.4
DEFAULT_TOP = 10
MAX_TOP = 20

SOURCE = "EASTMONEY"
BOARD_MARKET_ID = "90"
BOARD_FS = "m:90+t:2"
SECTOR_FIELDS = ("f2", "f3", "f12", "f13", "f14", "f20", "f62")

KIND_GAINER = "GAINER"
KIND_LOSER = "LOSER"
KIND_INFLOW = "INFLOW"
_MISSING_TOKENS = ("", "-", "--", "None", "null")


def to_top(value: int | None) -> int:
    requested = DEFAULT_TOP if value is None else int(value)
    return max(1, min(requested, MAX_TOP))


def build_sector_url(kind: str, top: int) -> str:
    if kind == KIND_LOSER:
        fid, order = "f3", "0"
    elif kind == KIND_INFLOW:
        fid, order = "f62", "1"
    else:
        fid, order = "f3", "1"
    query = urlencode({
        "pn": "1",
        "pz": str(top),
        "po": order,
        "fltt": "2",
        "invt": "2",
        "fid": fid,
        "fs": BOARD_FS,
        "fields": ",".join(SECTOR_FIELDS),
    })
    return f"{CLIST_ENDPOINT}?{query}"


def ensure_sector_host(url: str) -> None:
    host = urlparse(url).hostname or ""
    if host not in ALLOWED_HOSTS:
        raise ValueError(f"sector url host not allowed: {host}")


def parse_sector_payload(text: str, kind: str) -> list[dict[str, Any]]:
    """Board rows in upstream order; rows without a board code / name are dropped."""
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("sector payload is not json")
        return []

    data = (document or {}).get("data")
    if not isinstance(data, dict):
        return []
    diff = data.get("diff") or []
    if isinstance(diff, dict):
        diff = [diff[key] for key in sorted(diff.keys(), key=lambda k: int(k) if str(k).isdigit() else k)]

    items: list[dict[str, Any]] = []
    for entry in diff:
        if not isinstance(entry, dict):
            continue
        if str(entry.get("f13") or "").strip() != BOARD_MARKET_ID:
            continue
        code = str(entry.get("f12") or "").strip()
        name = str(entry.get("f14") or "").strip()
        if not code or not name:
            continue
        items.append({
            "code": code,
            "name": name,
            "kind": kind,
            "rank": len(items) + 1,
            "last": _num(entry.get("f2")),
            "changePct": _num(entry.get("f3")),
            "marketCap": _num(entry.get("f20")),
            "mainNetInflow": _num(entry.get("f62")),
        })
    return items


class EastmoneySectorProvider:
    """Top gainers / losers / main-capital inflow boards."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None,
                 clock: Callable[[], datetime] | None = None,
                 sleep: Callable[[float], Awaitable[None]] | None = None) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get  # injectable for tests
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))
        self._sleep = sleep or asyncio.sleep

    async def fetch(self, top: int = DEFAULT_TOP) -> dict[str, Any]:
        limit = to_top(top)
        now = self._clock()
        items: list[dict[str, Any]] = []
        failed: list[str] = []
        for kind in (KIND_GAINER, KIND_LOSER, KIND_INFLOW):
            try:
                text = await self._get_text(build_sector_url(kind, limit))
            except Exception as exc:  # one board list failing must not lose the others
                logger.warning("sector %s request failed: %s", kind, exc)
                failed.append(kind)
                continue
            items.extend(parse_sector_payload(text, kind))

        if not items:
            return self._payload(now, [], "sector_unavailable")
        return self._payload(now, items, "sector_partial" if failed else None)

    @staticmethod
    def _payload(now: datetime, items: list[dict[str, Any]], error: str | None) -> dict[str, Any]:
        return {
            "source": SOURCE,
            "fetchedAt": now.isoformat(timespec="seconds"),
            "asOf": None,  # the board list carries no upstream timestamp
            "items": items,
            "error": error,
        }

    async def _get_text(self, url: str) -> str:
        ensure_sector_host(url)
        last_error: Exception | None = None
        for attempt in range(1, MAX_ATTEMPTS + 1):
            try:
                return await self._single_get(url)
            except Exception as exc:
                last_error = exc
                logger.debug("sector attempt %s failed: %s", attempt, exc)
                if attempt < MAX_ATTEMPTS:
                    await self._sleep(RETRY_BACKOFF_SECONDS)
        raise last_error if last_error is not None else RuntimeError("sector request failed")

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


def build_sina_sector_url(kind: str, top: int) -> str:
    if kind == KIND_LOSER:
        sort, asc = "avg_changeratio", "1"
    elif kind == KIND_INFLOW:
        sort, asc = "netamount", "0"
    else:
        sort, asc = "avg_changeratio", "0"
    query = urlencode({
        "page": "1",
        "num": str(top),
        "sort": sort,
        "asc": asc,
        "fenlei": "0",
    })
    return f"{SINA_SECTOR_ENDPOINT}?{query}"


def ensure_sina_sector_host(url: str) -> None:
    host = urlparse(url).hostname or ""
    if host != SINA_SECTOR_HOST:
        raise ValueError(f"sector url host not allowed: {host}")


def parse_sina_sector_payload(text: str, kind: str) -> list[dict[str, Any]]:
    """Parse Sina MoneyFlow industry board JSON array using Decimal for percentages."""
    try:
        rows = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("sina sector payload is not json")
        return []
    if not isinstance(rows, list):
        return []

    items: list[dict[str, Any]] = []
    for entry in rows:
        if not isinstance(entry, dict):
            continue
        code = str(entry.get("category") or "").strip()
        name = str(entry.get("name") or "").strip()
        if not code or not name:
            continue
        raw_ratio = _decimal(entry.get("avg_changeratio"))
        change_pct = (
            format((raw_ratio * Decimal("100")).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP), "f")
            if raw_ratio is not None else None
        )
        items.append({
            "code": code,
            "name": name,
            "kind": kind,
            "rank": len(items) + 1,
            "last": _num(entry.get("avg_price")),
            "changePct": change_pct,
            "marketCap": None,
            "mainNetInflow": _num(entry.get("netamount")),
        })
    return items


class SinaSectorProvider:
    """Primary industry board provider via Sina MoneyFlow (3 parallel requests)."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None,
                 clock: Callable[[], datetime] | None = None,
                 sleep: Callable[[float], Awaitable[None]] | None = None) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))
        self._sleep = sleep or asyncio.sleep

    async def fetch(self, top: int = DEFAULT_TOP) -> dict[str, Any]:
        limit = to_top(top)
        now = self._clock()
        # Fetch the full Sina industry board snapshot (48 boards) in ONE request so
        # gainers, losers and net-inflow rankings always reflect identical numbers.
        try:
            text = await self._get_text(build_sina_sector_url(KIND_GAINER, 100))
            all_rows = parse_sina_sector_payload(text, KIND_GAINER)
        except Exception as exc:
            logger.warning("sina sector snapshot request failed: %s", exc)
            return self._payload(now, [], "sector_unavailable")

        if not all_rows:
            return self._payload(now, [], "sector_unavailable")

        def _re_rank(rows: list[dict[str, Any]], kind: str, key: str,
                     reverse: bool) -> list[dict[str, Any]]:
            valid: list[tuple[Decimal, dict[str, Any]]] = []
            for row in rows:
                raw_val = row.get(key)
                if raw_val is None or raw_val == "":
                    continue
                try:
                    valid.append((Decimal(str(raw_val)), row))
                except (InvalidOperation, ValueError):
                    continue
            valid.sort(key=lambda pair: pair[0], reverse=reverse)
            return [{**row, "kind": kind, "rank": idx + 1} for idx, (_, row) in enumerate(valid[:limit])]

        items: list[dict[str, Any]] = []
        items.extend(_re_rank(all_rows, KIND_GAINER, "changePct", True))
        items.extend(_re_rank(all_rows, KIND_LOSER, "changePct", False))
        items.extend(_re_rank(all_rows, KIND_INFLOW, "mainNetInflow", True))
        return self._payload(now, items, None)

    @staticmethod
    def _payload(now: datetime, items: list[dict[str, Any]], error: str | None) -> dict[str, Any]:
        iso = now.isoformat(timespec="seconds")
        return {
            "source": SINA_SOURCE,
            "fetchedAt": iso,
            "asOf": iso,
            "items": items,
            "error": error,
        }

    async def _get_text(self, url: str) -> str:
        ensure_sina_sector_host(url)
        last_error: Exception | None = None
        for attempt in range(1, MAX_ATTEMPTS + 1):
            try:
                return await self._single_get(url)
            except Exception as exc:
                last_error = exc
                logger.debug("sina sector attempt %s failed: %s", attempt, exc)
                if attempt < MAX_ATTEMPTS:
                    await self._sleep(RETRY_BACKOFF_SECONDS)
        raise last_error if last_error is not None else RuntimeError("sina sector request failed")

    async def _single_get(self, url: str) -> str:
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(url, headers={
                "Referer": "https://finance.sina.com.cn/",
                "User-Agent": "Mozilla/5.0",
            })
            response.raise_for_status()
            return response.text


class MarketSectorAggregator:
    """Primary -> backup sector board aggregator."""

    def __init__(self, primary: Any, backup: Any) -> None:
        self._primary = primary
        self._backup = backup

    async def fetch(self, top: int = DEFAULT_TOP) -> dict[str, Any]:
        primary_res = await self._primary.fetch(top)
        if primary_res.get("items"):
            return primary_res
        backup_res = await self._backup.fetch(top)
        if backup_res.get("items"):
            return backup_res
        return primary_res
