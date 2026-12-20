"""Tencent real-time quote adapter.

A-share and HK entities are keyed by (market, secid) and never merged:
    1.600519 -> sh600519 (CNY)
    116.00700 -> hk00700 (HKD)
"""
from __future__ import annotations

import json
import logging
import time
from decimal import Decimal, InvalidOperation
from typing import Any, Awaitable, Callable

import httpx

logger = logging.getLogger(__name__)

MARKET_A_SHARE = "A_SHARE"
MARKET_HK_STOCK = "HK_STOCK"

_A_SHARE_EXCHANGE = {"0": "sz", "1": "sh", "2": "bj"}
TENCENT_QUOTE_URL = "https://qt.gtimg.cn/q="
_CACHE_TTL_SECONDS = 15
# Tencent reports 总市值 / 流通市值 in 亿 (100 million); the unified DTO is in yuan.
_YI = Decimal("100000000")
_NUMERIC_FIELDS = (
    "price", "prev_close", "open", "high", "low", "change", "change_pct",
    "pe", "pb", "market_cap", "float_market_cap", "turnover", "turnover_rate",
    "amplitude", "dividend_yield",
)


class CircuitOpenError(RuntimeError):
    """Raised when the upstream circuit breaker is open."""


class SimpleCircuitBreaker:
    def __init__(self, failure_threshold: int = 3, cooldown_seconds: float = 30.0) -> None:
        self._threshold = failure_threshold
        self._cooldown = cooldown_seconds
        self._failures = 0
        self._opened_at: float | None = None

    def allow(self) -> bool:
        if self._opened_at is None:
            return True
        if time.monotonic() - self._opened_at >= self._cooldown:
            self._opened_at = None
            self._failures = 0
            return True
        return False

    def record_success(self) -> None:
        self._failures = 0
        self._opened_at = None

    def record_failure(self) -> None:
        self._failures += 1
        if self._failures >= self._threshold:
            self._opened_at = time.monotonic()


def to_tencent_symbol(market: str, secid: str) -> str:
    try:
        exchange, code = secid.split(".", 1)
    except ValueError as exc:
        raise ValueError(f"invalid secid: {secid}") from exc
    if market == MARKET_A_SHARE:
        prefix = _A_SHARE_EXCHANGE.get(exchange)
        if prefix is None:
            raise ValueError(f"unsupported A-share secid prefix: {exchange}")
        return f"{prefix}{code}"
    if market == MARKET_HK_STOCK:
        if exchange != "116":
            raise ValueError(f"HK secid must start with 116., got {secid}")
        return f"hk{code}"
    raise ValueError(f"unsupported market: {market}")


def quote_cache_key(market: str, secid: str) -> str:
    return f"sb2:quote:{market}:{secid}"


def _decimal(value: str | None) -> Decimal | None:
    if value is None:
        return None
    text = value.strip()
    if text in ("", "-", "--"):
        return None
    try:
        return Decimal(text)
    except InvalidOperation:
        return None


def _field(fields: list[str], index: int) -> str:
    return fields[index] if index < len(fields) else ""


def _scaled(value: Decimal | None, factor: Decimal) -> Decimal | None:
    return None if value is None else value * factor


def parse_quote_line(line: str) -> dict[str, Any] | None:
    """Parse a single ``v_sh600519="..."`` line into raw metrics.

    Field indexes follow the documented Tencent snapshot layout:
    4 prev close, 30 quote time, 31/32 change/change pct, 33/34 high/low,
    38 turnover rate, 39 PE, 43 amplitude, 44 float market cap (亿),
    45 total market cap (亿), 46 PB, 64 dividend yield (A-share),
    47 dividend yield (HK).

    When the field is absent or blank (e.g. truncated payloads), it stays ``None``
    (never ``0``).
    """
    if "=" not in line:
        return None
    symbol_part, _, payload = line.partition("=")
    symbol = symbol_part.strip()
    if symbol.startswith("v_"):
        symbol = symbol[2:]
    payload = payload.strip().rstrip(";").strip('"')
    fields = payload.split("~")
    if len(fields) < 40 or not _field(fields, 1).strip():
        return None
    return {
        "symbol": symbol,
        "name": _field(fields, 1),
        "price": _decimal(_field(fields, 3)),
        "prev_close": _decimal(_field(fields, 4)),
        "open": _decimal(_field(fields, 5)),
        "volume": _decimal(_field(fields, 6)),
        "as_of": _field(fields, 30),
        "change": _decimal(_field(fields, 31)),
        "change_pct": _decimal(_field(fields, 32)),
        "high": _decimal(_field(fields, 33)),
        "low": _decimal(_field(fields, 34)),
        "turnover": _decimal(_field(fields, 38)),
        "turnover_rate": _decimal(_field(fields, 38)),
        "pe": _decimal(_field(fields, 39)),
        "amplitude": _decimal(_field(fields, 43)),
        "float_market_cap": _scaled(_decimal(_field(fields, 44)), _YI),
        "market_cap": _scaled(_decimal(_field(fields, 45)), _YI),
        "pb": _decimal(_field(fields, 46)),
        "dividend_yield": _decimal(_field(fields, 47 if symbol.startswith("hk") else 64)),
    }


def parse_response(text: str) -> dict[str, dict[str, Any]]:
    result: dict[str, dict[str, Any]] = {}
    for line in text.splitlines():
        for token in line.split(";"):
            token = token.strip()
            if not token:
                continue
            parsed = parse_quote_line(token)
            if parsed:
                result[parsed["symbol"]] = parsed
    return result


def _normalize_numbers(quote: dict[str, Any]) -> dict[str, Any]:
    for field in _NUMERIC_FIELDS:
        if field in quote and quote[field] is not None and not isinstance(quote[field], Decimal):
            quote[field] = _decimal(str(quote[field]))
    return quote


class TencentQuoteProvider:
    def __init__(self, redis_client: Any | None = None, timeout_seconds: float = 3.0,
                 cache_ttl_seconds: int = _CACHE_TTL_SECONDS) -> None:
        self._redis = redis_client
        self._timeout = timeout_seconds
        self._ttl = cache_ttl_seconds
        self._memory: dict[str, tuple[float, dict[str, Any]]] = {}
        self._breaker = SimpleCircuitBreaker()
        # injectable for tests; when None a real httpx client is used
        self.http_get: Callable[[str], Awaitable[str]] | None = None

    async def _get_text(self, symbols: str) -> str:
        url = TENCENT_QUOTE_URL + symbols
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.get(url)
            response.raise_for_status()
            return response.text

    async def _cache_get(self, key: str) -> dict[str, Any] | None:
        entry = self._memory.get(key)
        if entry is not None and entry[0] > time.monotonic():
            return _normalize_numbers(dict(entry[1]))
        if self._redis is not None:
            try:
                raw = await self._redis.get(key)
                if raw:
                    data = json.loads(raw)
                    data = _normalize_numbers(data)
                    self._memory[key] = (time.monotonic() + self._ttl, data)
                    return dict(data)
            except Exception as exc:  # cache is best-effort only
                logger.debug("quote redis cache get failed: %s", exc)
        return None

    async def _cache_set(self, key: str, value: dict[str, Any]) -> None:
        self._memory[key] = (time.monotonic() + self._ttl, value)
        if self._redis is not None:
            try:
                await self._redis.set(key, json.dumps(value, ensure_ascii=False, default=str), ex=self._ttl)
            except Exception as exc:
                logger.debug("quote redis cache set failed: %s", exc)

    async def fetch(self, items: list[dict[str, str]]) -> list[dict[str, Any]]:
        results: list[dict[str, Any]] = []
        missing: list[dict[str, str]] = []
        for item in items:
            market, secid = item["market"], item["secid"]
            cached = await self._cache_get(quote_cache_key(market, secid))
            if cached is not None:
                cached.update({"market": market, "secid": secid,
                               "currency": "CNY" if market == MARKET_A_SHARE else "HKD",
                               "cache_hit": True})
                results.append(cached)
            else:
                missing.append(item)

        if not missing:
            return results

        if not self._breaker.allow():
            raise CircuitOpenError("tencent quote upstream circuit is open")

        try:
            symbols = ",".join(to_tencent_symbol(i["market"], i["secid"]) for i in missing)
            parsed = parse_response(await self._get_text(symbols))
            self._breaker.record_success()
        except Exception:
            self._breaker.record_failure()
            raise

        for item in missing:
            market, secid = item["market"], item["secid"]
            symbol = to_tencent_symbol(market, secid)
            quote = parsed.get(symbol)
            if quote is None:
                results.append({"market": market, "secid": secid,
                                "currency": "CNY" if market == MARKET_A_SHARE else "HKD",
                                "error": "quote_not_found", "cache_hit": False})
                continue
            enriched = dict(quote)
            enriched.update({"market": market, "secid": secid,
                             "currency": "CNY" if market == MARKET_A_SHARE else "HKD",
                             "cache_hit": False})
            await self._cache_set(quote_cache_key(market, secid), enriched)
            results.append(enriched)
        return results
