"""Market breadth: limit-up / limit-down counts plus advance / decline counts.

Two independent sources, both free:

* ``push2ex.eastmoney.com`` limit-up / limit-down pools — ``data.tc`` is the
  number of names in the pool for the requested trading day;
* ``push2.eastmoney.com`` full A-share list sorted by change percent — the
  server caps ``pz`` at 100, so counting every row would take ~60 requests.
  Instead the counts are derived with a **page-level binary search** on the
  sorted list: the number of advancing names is the length of the "> 0" prefix,
  flat names are the ``== 0`` run right after it, and the remainder is declining
  plus suspended names.

Hard rules:

* host whitelist — only ``push2ex.eastmoney.com`` and ``push2.eastmoney.com``;
* a bounded request budget (``MAX_PAGE_REQUESTS``); exceeding it degrades to an
  explicit error instead of a partial guess;
* the sorted-order assumption is **verified** on every page that is read: a
  violation returns ``breadth_unsorted`` rather than a wrong count;
* suspended names (no change percent) are never folded into "down": when their
  exact number cannot be proven, ``down`` / ``unknown`` stay ``None``.
"""
from __future__ import annotations

import asyncio
import json
import logging
import math
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
from typing import Any, Awaitable, Callable
from urllib.parse import urlencode, urlparse

import httpx

logger = logging.getLogger(__name__)

SHANGHAI = timezone(timedelta(hours=8))

LIMIT_UP_ENDPOINT = "https://push2ex.eastmoney.com/getTopicZTPool"
LIMIT_DOWN_ENDPOINT = "https://push2ex.eastmoney.com/getTopicDTPool"
CLIST_ENDPOINT = "https://push2.eastmoney.com/api/qt/clist/get"
ALLOWED_HOSTS = frozenset({"push2ex.eastmoney.com", "push2.eastmoney.com"})

TENCENT_RANK_ENDPOINT = "https://proxy.finance.qq.com/cgi/cgi-bin/rank/hs/getBoardRankList"
TENCENT_RANK_HOST = "proxy.finance.qq.com"
TENCENT_ALLOWED_HOSTS = frozenset({"push2ex.eastmoney.com", TENCENT_RANK_HOST})
TENCENT_SOURCE = "TENCENT"

DEFAULT_TIMEOUT_SECONDS = 3.0
MAX_ATTEMPTS = 2
RETRY_BACKOFF_SECONDS = 0.4

SOURCE = "EASTMONEY"
METHOD = "PAGE_BINARY_SEARCH"
POOL_TOKEN = "7eea3edcaed734bea9cbfc24409ed989"
A_SHARE_FS = "m:0+t:6,m:0+t:80,m:1+t:2,m:1+t:23,m:0+t:81+s:2048"
PAGE_SIZE = 100
MAX_PAGE_REQUESTS = 10
MAX_FLAT_SCAN_PAGES = 1
_MISSING_TOKENS = ("", "-", "--", "None", "null")

ERROR_UNAVAILABLE = "breadth_unavailable"
ERROR_BUDGET = "breadth_budget_exceeded"
ERROR_UNSORTED = "breadth_unsorted"
ERROR_SUSPENDED = "breadth_suspended_unverified"
ERROR_LIMIT = "breadth_limit_unavailable"


def to_trade_date(value: str) -> date:
    text = (value or "").strip()
    try:
        return datetime.strptime(text, "%Y-%m-%d").date()
    except ValueError as exc:
        raise ValueError(f"invalid trade date: {value}") from exc


def build_pool_url(kind: str, day: date) -> str:
    endpoint = LIMIT_UP_ENDPOINT if kind == "up" else LIMIT_DOWN_ENDPOINT
    sort = "fbt:asc" if kind == "up" else "fund:asc"
    query = urlencode({
        "ut": POOL_TOKEN,
        "dpt": "wz.ztzt",
        "Pageindex": "0",
        "pagesize": "1",
        "sort": sort,
        "date": day.strftime("%Y%m%d"),
    })
    return f"{endpoint}?{query}"


def build_clist_url(page: int) -> str:
    query = urlencode({
        "pn": str(page),
        "pz": str(PAGE_SIZE),
        "po": "1",
        "fltt": "2",
        "invt": "2",
        "fid": "f3",
        "fs": A_SHARE_FS,
        "fields": "f3",
    })
    return f"{CLIST_ENDPOINT}?{query}"


def ensure_breadth_host(url: str) -> None:
    host = urlparse(url).hostname or ""
    if host not in ALLOWED_HOSTS:
        raise ValueError(f"breadth url host not allowed: {host}")


def parse_pool_payload(text: str) -> dict[str, Any]:
    """``{"count": int|None, "date": iso|None}``; a pool without data yields ``None``."""
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("limit pool payload is not json")
        return {"count": None, "date": None}

    data = (document or {}).get("data")
    if not isinstance(data, dict):
        return {"count": None, "date": None}

    count = data.get("tc")
    count_value = int(count) if isinstance(count, int) and count >= 0 else None
    raw_date = str(data.get("qdate") or "").strip()
    pool_date = None
    if len(raw_date) == 8 and raw_date.isdigit():
        pool_date = f"{raw_date[0:4]}-{raw_date[4:6]}-{raw_date[6:8]}"
    return {"count": count_value, "date": pool_date}


def parse_clist_payload(text: str) -> tuple[int | None, list[Decimal | None]]:
    """``(total, change_pct_values)`` for one page; values keep their order."""
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("breadth clist payload is not json")
        return None, []

    data = (document or {}).get("data")
    if not isinstance(data, dict):
        return None, []

    total = data.get("total")
    total_value = int(total) if isinstance(total, int) and total >= 0 else None
    diff = data.get("diff") or []
    if isinstance(diff, dict):
        diff = [diff[key] for key in sorted(diff.keys(), key=lambda k: int(k) if str(k).isdigit() else k)]

    values: list[Decimal | None] = []
    for entry in diff:
        if not isinstance(entry, dict):
            continue
        values.append(_decimal(entry.get("f3")))
    return total_value, values


def violates_sorted_order(values: list[Decimal | None]) -> bool:
    """Descending change percent, with missing values only as a suffix."""
    seen_missing = False
    previous: Decimal | None = None
    for value in values:
        if value is None:
            seen_missing = True
            continue
        if seen_missing:
            return True
        if previous is not None and value > previous:
            return True
        previous = value
    return False


class _Budget:
    def __init__(self, maximum: int) -> None:
        self.maximum = maximum
        self.used = 0

    def take(self) -> bool:
        if self.used >= self.maximum:
            return False
        self.used += 1
        return True


class EastmoneyBreadthProvider:
    """Limit-up / limit-down counts plus advance / decline counts."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None,
                 clock: Callable[[], datetime] | None = None,
                 sleep: Callable[[float], Awaitable[None]] | None = None) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get  # injectable for tests
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))
        self._sleep = sleep or asyncio.sleep
        self._pages: dict[int, list[Decimal | None]] = {}
        self._total: int | None = None

    async def fetch(self, trade_date: str | None = None) -> dict[str, Any]:
        now = self._clock()
        day = to_trade_date(trade_date) if trade_date else now.date()
        self._pages = {}
        self._total = None

        limit_up, limit_up_date = await self._pool("up", day)
        limit_down, limit_down_date = await self._pool("down", day)
        counts, counts_error = await self._counts()

        error = counts_error
        if error is None and (limit_up is None or limit_down is None):
            error = ERROR_LIMIT

        return {
            "source": SOURCE,
            "fetchedAt": now.isoformat(timespec="seconds"),
            "asOf": limit_up_date or limit_down_date,
            "tradeDate": limit_up_date or limit_down_date,
            "total": counts.get("total"),
            "up": counts.get("up"),
            "down": counts.get("down"),
            "flat": counts.get("flat"),
            "unknown": counts.get("unknown"),
            "limitUp": limit_up,
            "limitDown": limit_down,
            "method": METHOD,
            "items": [],
            "error": error,
        }

    async def _pool(self, kind: str, day: date) -> tuple[int | None, str | None]:
        try:
            text = await self._get_text(build_pool_url(kind, day))
        except Exception as exc:
            logger.warning("limit %s pool failed: %s", kind, exc)
            return None, None
        parsed = parse_pool_payload(text)
        return parsed["count"], parsed["date"]

    async def _counts(self) -> tuple[dict[str, int | None], str | None]:
        """Counts that are provably exact; anything unprovable stays absent."""
        budget = _Budget(MAX_PAGE_REQUESTS)
        try:
            first = await self._page(1, budget)
        except Exception as exc:
            logger.warning("breadth first page failed: %s", exc)
            return {}, ERROR_UNAVAILABLE
        if first is None:
            return {}, ERROR_BUDGET

        total = self._total
        if total is None or total == 0 or not first:
            return {"total": total}, ERROR_UNAVAILABLE
        if violates_sorted_order(first):
            return {"total": total}, ERROR_UNSORTED

        pages = max(1, math.ceil(total / PAGE_SIZE))
        exact: dict[str, int | None] = {"total": total}
        try:
            boundary = await self._up_boundary(pages, budget)
            if boundary is None:
                return exact, ERROR_BUDGET
            if boundary is _UNSORTED:
                return exact, ERROR_UNSORTED

            page_no, page_values = boundary
            up = (page_no - 1) * PAGE_SIZE + sum(
                1 for value in page_values if value is not None and value > 0)
            exact = {"total": total, "up": up}

            flat = 0
            unknown = 0
            scanned = 0
            current_page, current_values = page_no, page_values
            while True:
                for value in current_values:
                    if value is None:
                        unknown += 1
                    elif value == 0:
                        flat += 1
                    elif value > 0 and scanned > 0:
                        return exact, ERROR_UNSORTED
                if not current_values or current_values[0] is None or current_values[0] < 0:
                    break
                if scanned >= MAX_FLAT_SCAN_PAGES:
                    break
                scanned += 1
                nxt = await self._page(current_page + 1, budget)
                if nxt is None:
                    return exact, ERROR_BUDGET
                current_page += 1
                current_values = nxt
                if violates_sorted_order(current_values):
                    return exact, ERROR_UNSORTED

            exact = {"total": total, "up": up, "flat": flat}
            tail = await self._page(pages, budget)
            if tail is None:
                return exact, ERROR_BUDGET
            if violates_sorted_order(tail):
                return exact, ERROR_UNSORTED
            if any(value is None for value in tail):
                # suspended names exist, but their exact number is not provable
                return exact, ERROR_SUSPENDED

            down = total - up - flat - unknown
            if down < 0:
                return exact, ERROR_UNSORTED
            return {"total": total, "up": up, "down": down, "flat": flat, "unknown": unknown}, None
        except Exception as exc:  # a mid-scan outage keeps only what was proven
            logger.warning("breadth scan failed: %s", exc)
            return exact, ERROR_UNAVAILABLE

    async def _up_boundary(self, pages: int,
                           budget: _Budget) -> tuple[int, list[Decimal | None]] | str | None:
        """Largest page whose first value is > 0 (page 1 when none qualifies)."""
        low, high = 1, pages
        best: tuple[int, list[Decimal | None]] | None = None
        while low <= high:
            middle = (low + high) // 2
            page = await self._page(middle, budget)
            if page is None:
                return None
            if violates_sorted_order(page):
                return _UNSORTED
            first_value = page[0] if page else None
            if first_value is not None and first_value > 0:
                best = (middle, page)
                low = middle + 1
            else:
                high = middle - 1
        if best is not None:
            return best
        first = await self._page(1, budget)
        if first is None:
            return None
        return (1, first)

    async def _page(self, page: int, budget: _Budget) -> list[Decimal | None] | None:
        if page in self._pages:
            return self._pages[page]
        if not budget.take():
            return None
        text = await self._get_text(build_clist_url(page))
        total, values = parse_clist_payload(text)
        if total is not None and self._total is None:
            self._total = total
        self._pages[page] = values
        return values

    async def _get_text(self, url: str) -> str:
        ensure_breadth_host(url)
        last_error: Exception | None = None
        for attempt in range(1, MAX_ATTEMPTS + 1):
            try:
                return await self._single_get(url)
            except Exception as exc:
                last_error = exc
                logger.debug("breadth attempt %s failed: %s", attempt, exc)
                if attempt < MAX_ATTEMPTS:
                    await self._sleep(RETRY_BACKOFF_SECONDS)
        raise last_error if last_error is not None else RuntimeError("breadth request failed")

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


_UNSORTED = "UNSORTED"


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


def build_tencent_rank_url(page: int, page_size: int = PAGE_SIZE) -> str:
    offset = max(0, (int(page) - 1) * int(page_size))
    query = urlencode({
        "_appver": "11.17.0",
        "board_code": "aStock",
        "sort_type": "priceRatio",
        "direct": "down",
        "offset": str(offset),
        "count": str(page_size),
    })
    return f"{TENCENT_RANK_ENDPOINT}?{query}"


def ensure_tencent_breadth_host(url: str) -> None:
    host = urlparse(url).hostname or ""
    if host not in TENCENT_ALLOWED_HOSTS:
        raise ValueError(f"breadth url host not allowed: {host}")


def parse_tencent_rank_payload(text: str) -> tuple[int | None, list[Decimal | None]]:
    """``(total, change_pct_values)`` from Tencent ``getBoardRankList``; suspended rows yield ``None``."""
    try:
        document = json.loads(text)
    except (TypeError, ValueError):
        logger.debug("tencent rank payload is not json")
        return None, []

    if (document or {}).get("code") not in (0, "0", None):
        return None, []
    data = (document or {}).get("data")
    if not isinstance(data, dict):
        return None, []

    raw_total = data.get("total")
    try:
        total_value = int(raw_total) if raw_total is not None and int(raw_total) >= 0 else None
    except (TypeError, ValueError):
        total_value = None

    rank_list = data.get("rank_list") or []
    if not isinstance(rank_list, list):
        return total_value, []

    values: list[Decimal | None] = []
    for entry in rank_list:
        if not isinstance(entry, dict):
            continue
        state = str(entry.get("state") or "").strip()
        if state:
            values.append(None)
        else:
            values.append(_decimal(entry.get("zdf")))
    return total_value, values


class TencentBreadthProvider:
    """Primary breadth provider: Tencent rank binary search + Eastmoney limit pools."""

    def __init__(self, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 http_get: Callable[[str], Awaitable[str]] | None = None,
                 clock: Callable[[], datetime] | None = None,
                 sleep: Callable[[float], Awaitable[None]] | None = None) -> None:
        self._timeout = timeout_seconds
        self.http_get = http_get
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))
        self._sleep = sleep or asyncio.sleep

    async def fetch(self, trade_date: str | None = None) -> dict[str, Any]:
        now = self._clock()
        day = to_trade_date(trade_date) if trade_date else now.date()

        (limit_up, limit_up_date), (limit_down, limit_down_date), (counts, counts_error) = (
            await asyncio.gather(
                self._pool("up", day),
                self._pool("down", day),
                self._counts(),
            )
        )

        error = counts_error
        if error is None and (limit_up is None or limit_down is None):
            error = ERROR_LIMIT

        return {
            "source": TENCENT_SOURCE,
            "fetchedAt": now.isoformat(timespec="seconds"),
            "asOf": now.isoformat(timespec="seconds"),
            "tradeDate": limit_up_date or limit_down_date,
            "total": counts.get("total"),
            "up": counts.get("up"),
            "down": counts.get("down"),
            "flat": counts.get("flat"),
            "unknown": counts.get("unknown"),
            "limitUp": limit_up,
            "limitDown": limit_down,
            "method": METHOD,
            "items": [],
            "error": error,
        }

    async def _pool(self, kind: str, day: date) -> tuple[int | None, str | None]:
        try:
            text = await self._get_text(build_pool_url(kind, day))
        except Exception as exc:
            logger.warning("limit %s pool failed: %s", kind, exc)
            return None, None
        parsed = parse_pool_payload(text)
        return parsed["count"], parsed["date"]

    async def _counts(self) -> tuple[dict[str, int | None], str | None]:
        budget = _Budget(MAX_PAGE_REQUESTS)
        pages_cache: dict[int, list[Decimal | None]] = {}
        total_box: list[int | None] = [None]
        try:
            first = await self._page(1, budget, pages_cache, total_box)
        except Exception as exc:
            logger.warning("tencent breadth first page failed: %s", exc)
            return {}, ERROR_UNAVAILABLE
        if first is None:
            return {}, ERROR_BUDGET

        total = total_box[0]
        if total is None or total == 0 or not first:
            return {"total": total}, ERROR_UNAVAILABLE
        if violates_sorted_order(first):
            return {"total": total}, ERROR_UNSORTED

        pages = max(1, math.ceil(total / PAGE_SIZE))
        exact: dict[str, int | None] = {"total": total}
        try:
            boundary = await self._up_boundary(pages, budget, pages_cache, total_box)
            if boundary is None:
                return exact, ERROR_BUDGET
            if boundary is _UNSORTED:
                return exact, ERROR_UNSORTED

            page_no, page_values = boundary
            up = (page_no - 1) * PAGE_SIZE + sum(
                1 for value in page_values if value is not None and value > 0)
            exact = {"total": total, "up": up}

            flat = 0
            scanned = 0
            current_page, current_values = page_no, page_values
            while True:
                for value in current_values:
                    if value is None and current_page < pages:
                        return exact, ERROR_SUSPENDED
                    if value == 0:
                        flat += 1
                    elif value is not None and value > 0 and scanned > 0:
                        return exact, ERROR_UNSORTED
                if current_page >= pages:
                    break
                if not current_values or current_values[-1] is None or current_values[-1] < 0:
                    break
                if scanned >= MAX_FLAT_SCAN_PAGES:
                    break
                scanned += 1
                nxt = await self._page(current_page + 1, budget, pages_cache, total_box)
                if nxt is None:
                    return exact, ERROR_BUDGET
                current_page += 1
                current_values = nxt
                if violates_sorted_order(current_values):
                    return exact, ERROR_UNSORTED

            exact = {"total": total, "up": up, "flat": flat}
            tail = await self._page(pages, budget, pages_cache, total_box)
            if tail is None:
                return exact, ERROR_BUDGET
            if violates_sorted_order(tail):
                return exact, ERROR_UNSORTED

            tail_unknown = sum(1 for value in tail if value is None)
            if tail_unknown > 0 and (not tail or tail[0] is None):
                return exact, ERROR_SUSPENDED

            down = total - up - flat - tail_unknown
            if down < 0:
                return exact, ERROR_UNSORTED
            return {"total": total, "up": up, "down": down, "flat": flat, "unknown": tail_unknown}, None
        except Exception as exc:
            logger.warning("tencent breadth scan failed: %s", exc)
            return exact, ERROR_UNAVAILABLE

    async def _up_boundary(self, pages: int, budget: _Budget,
                           pages_cache: dict[int, list[Decimal | None]],
                           total_box: list[int | None]) -> tuple[int, list[Decimal | None]] | str | None:
        low, high = 1, pages
        best: tuple[int, list[Decimal | None]] | None = None
        while low <= high:
            middle = (low + high) // 2
            page = await self._page(middle, budget, pages_cache, total_box)
            if page is None:
                return None
            if violates_sorted_order(page):
                return _UNSORTED
            first_value = page[0] if page else None
            if first_value is not None and first_value > 0:
                best = (middle, page)
                low = middle + 1
            else:
                high = middle - 1
        if best is not None:
            return best
        first = await self._page(1, budget, pages_cache, total_box)
        if first is None:
            return None
        return (1, first)

    async def _page(self, page: int, budget: _Budget,
                    pages_cache: dict[int, list[Decimal | None]],
                    total_box: list[int | None]) -> list[Decimal | None] | None:
        if page in pages_cache:
            return pages_cache[page]
        if not budget.take():
            return None
        text = await self._get_text(build_tencent_rank_url(page))
        total, values = parse_tencent_rank_payload(text)
        if total is not None and total_box[0] is None:
            total_box[0] = total
        pages_cache[page] = values
        return values

    async def _get_text(self, url: str) -> str:
        ensure_tencent_breadth_host(url)
        last_error: Exception | None = None
        for attempt in range(1, MAX_ATTEMPTS + 1):
            try:
                return await self._single_get(url)
            except Exception as exc:
                last_error = exc
                logger.debug("tencent breadth attempt %s failed: %s", attempt, exc)
                if attempt < MAX_ATTEMPTS:
                    await self._sleep(RETRY_BACKOFF_SECONDS)
        raise last_error if last_error is not None else RuntimeError("breadth request failed")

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


class MarketBreadthAggregator:
    """Primary -> backup breadth aggregator."""

    def __init__(self, primary: Any, backup: Any) -> None:
        self._primary = primary
        self._backup = backup

    async def fetch(self, trade_date: str | None = None) -> dict[str, Any]:
        primary_res = await self._primary.fetch(trade_date)
        if primary_res.get("up") is not None:
            return primary_res
        backup_res = await self._backup.fetch(trade_date)
        if backup_res.get("up") is not None:
            return backup_res
        return primary_res
