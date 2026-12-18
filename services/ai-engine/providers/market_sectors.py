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
from decimal import Decimal, InvalidOperation
from typing import Any, Awaitable, Callable
from urllib.parse import urlencode, urlparse

import httpx

logger = logging.getLogger(__name__)

SHANGHAI = timezone(timedelta(hours=8))

CLIST_ENDPOINT = "https://push2.eastmoney.com/api/qt/clist/get"
ALLOWED_HOSTS = frozenset({"push2.eastmoney.com"})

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
