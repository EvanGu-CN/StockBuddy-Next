"""Real-time quote aggregation: Tencent (primary) -> Eastmoney (backup).

Responsibilities
----------------
* call the primary source once, then retry **only the unresolved entities** on
  the backup source;
* normalise both providers into one DTO that always carries ``source``,
  ``asOf`` and ``stale``;
* never invent numbers: a missing value stays ``None`` (JSON ``null``) and the
  entity keeps an explicit ``error`` code instead of a zero price.

A/H entities stay strictly separate: the aggregation key is ``(market, secid)``
so ``A_SHARE:1.601318`` and ``HK_STOCK:116.02318`` never overwrite each other.
"""
from __future__ import annotations

import logging
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from typing import Any, Callable, Iterable, Protocol

from providers.eastmoney import to_eastmoney_secid

logger = logging.getLogger(__name__)

SOURCE_TENCENT = "TENCENT"
SOURCE_EASTMONEY = "EASTMONEY"

HEALTH_OK = "OK"
HEALTH_DEGRADED = "DEGRADED"
HEALTH_DOWN = "DOWN"

SHANGHAI = timezone(timedelta(hours=8))
_TENCENT_TIME_FORMAT = "%Y%m%d%H%M%S"


class QuoteProvider(Protocol):
    async def fetch(self, items: list[dict[str, str]]) -> list[dict[str, Any]]:
        ...


class QuoteAggregator:
    """Failover chain with a single unified response contract for the Java side."""

    def __init__(self, primary: QuoteProvider, backup: QuoteProvider | None = None,
                 clock: Callable[[], datetime] | None = None) -> None:
        self._primary = primary
        self._backup = backup
        self._clock = clock or (lambda: datetime.now(tz=SHANGHAI))

    async def fetch(self, items: Iterable[dict[str, str]]) -> dict[str, Any]:
        targets = [_normalize_target(item) for item in items]
        fetched_at = self._clock()
        resolved: dict[tuple[str, str], dict[str, Any]] = {}

        valid = [t for t in targets if not t.get("error")]
        if valid:
            for raw in await self._safe_fetch(self._primary, valid):
                _store(resolved, raw, SOURCE_TENCENT)

            unresolved = [t for t in valid if not _has_value(resolved.get((t["market"], t["secid"])))]
            if unresolved and self._backup is not None:
                for raw in await self._safe_fetch(self._backup, unresolved):
                    _store(resolved, raw, SOURCE_EASTMONEY)

        output: list[dict[str, Any]] = []
        for target in targets:
            key = (target["market"], target["secid"])
            if target.get("error"):
                output.append(_unified_missing(key[0], key[1], target["error"], fetched_at))
            else:
                output.append(_unified(resolved.get(key), key[0], key[1], fetched_at))

        return {
            "items": output,
            "sourceHealth": _health(output),
            "asOf": fetched_at.isoformat(timespec="seconds"),
        }

    async def _safe_fetch(self, provider: QuoteProvider | None,
                          items: list[dict[str, str]]) -> list[dict[str, Any]]:
        if provider is None or not items:
            return []
        payload = [{"market": item["market"], "secid": item["secid"]} for item in items]
        try:
            return await provider.fetch(payload)
        except Exception as exc:  # a single source failing must never fail the batch
            logger.warning("quote provider failed: %s", exc)
            return []


def _normalize_target(item: dict[str, str]) -> dict[str, str]:
    market = (item.get("market") or "").strip()
    secid = (item.get("secid") or "").strip()
    target = {"market": market, "secid": secid}
    try:
        to_eastmoney_secid(market, secid)
    except ValueError:
        target["error"] = "invalid_target"
    return target


def _has_value(raw: dict[str, Any] | None) -> bool:
    return raw is not None and raw.get("price") is not None and not raw.get("error")


def _store(resolved: dict[tuple[str, str], dict[str, Any]],
           raw: dict[str, Any], source: str) -> None:
    market, secid = raw.get("market"), raw.get("secid")
    if not market or not secid:
        return
    enriched = dict(raw)
    enriched["_source"] = source
    resolved[(market, secid)] = enriched


def _unified(raw: dict[str, Any] | None, market: str, secid: str,
             fetched_at: datetime) -> dict[str, Any]:
    if raw is None or raw.get("price") is None:
        error = (raw or {}).get("error") or "quote_unavailable"
        return _unified_missing(market, secid, error, fetched_at)

    quote_time = _quote_time(raw) or fetched_at
    return {
        "market": market,
        "secid": secid,
        "currency": raw.get("currency") or ("CNY" if market == "A_SHARE" else "HKD"),
        "name": raw.get("name") or None,
        "last": _num(raw.get("price")),
        "prevClose": _num(raw.get("prev_close")),
        "change": _num(raw.get("change")),
        "changePct": _num(raw.get("change_pct")),
        "open": _num(raw.get("open")),
        "high": _num(raw.get("high")),
        "low": _num(raw.get("low")),
        "pe": _num(raw.get("pe")),
        "pb": _num(raw.get("pb")),
        "marketCap": _num(raw.get("market_cap")),
        "floatMarketCap": _num(raw.get("float_market_cap")),
        "dividendYield": _num(raw.get("dividend_yield")),
        "turnoverRate": _num(raw.get("turnover_rate")),
        "source": raw.get("_source") or SOURCE_TENCENT,
        # a provider-level cache hit was not fetched now, so it is flagged stale
        "stale": bool(raw.get("cache_hit")),
        "asOf": quote_time.isoformat(timespec="seconds"),
        "error": None,
    }


def _unified_missing(market: str, secid: str, error: str, as_of: datetime) -> dict[str, Any]:
    return {
        "market": market,
        "secid": secid,
        "currency": "CNY" if market == "A_SHARE" else ("HKD" if market == "HK_STOCK" else None),
        "name": None,
        "last": None,
        "prevClose": None,
        "change": None,
        "changePct": None,
        "open": None,
        "high": None,
        "low": None,
        "pe": None,
        "pb": None,
        "marketCap": None,
        "floatMarketCap": None,
        "dividendYield": None,
        "turnoverRate": None,
        "source": None,
        "stale": False,
        "asOf": as_of.isoformat(timespec="seconds"),
        "error": error,
    }


def _health(items: list[dict[str, Any]]) -> str:
    if not items:
        return HEALTH_DOWN
    priced = [item for item in items if item.get("last") is not None]
    if not priced:
        return HEALTH_DOWN
    if len(priced) != len(items):
        return HEALTH_DEGRADED
    if any(item.get("stale") or item.get("source") == SOURCE_EASTMONEY for item in priced):
        return HEALTH_DEGRADED
    return HEALTH_OK


def _num(value: Any) -> str | None:
    if value is None:
        return None
    if isinstance(value, Decimal) and not value.is_finite():
        return None
    try:
        return format(Decimal(str(value)) if not isinstance(value, Decimal) else value, "f")
    except Exception:
        return None


def _quote_time(raw: dict[str, Any]) -> datetime | None:
    as_of = raw.get("as_of")
    if not as_of:
        return None
    try:
        return datetime.strptime(str(as_of).strip(), _TENCENT_TIME_FORMAT).replace(tzinfo=SHANGHAI)
    except ValueError:
        return None
