"""自选动态：把 A 股（巨潮）与港股（披露易）公告合并成一条可读的新闻/公告流。

设计红线：

* 只做「取回 + 分类 + 排序」，不做摘要生成——四行摘要里的每个字段都能追溯到原文
  （事件类型来自标题关键词、金额只在标题含明确单位时提取、时间来自上游时间戳）；
* 单只标的失败不影响其余标的，失败原因按标的上报；
* 请求数量有上限（``MAX_ITEMS``），避免一次拖动 20 只自选就打爆上游。
"""
from __future__ import annotations

import asyncio
import logging
import time
from datetime import datetime, timedelta, timezone
from typing import Any

from providers.cninfo_filings import CninfoFilings, extract_amount
from providers.hkex_filings import HkexFilings

logger = logging.getLogger(__name__)

SOURCE = "CNINFO+HKEX"
MAX_ITEMS = 8
DEFAULT_PER_ITEM = 6
MAX_PER_ITEM = 10

_HKEX_TYPE_RULES: tuple[tuple[str, str], ...] = (
    ("Annual Report", "ANNUAL_REPORT"),
    ("Interim Report", "INTERIM_REPORT"),
    ("Quarterly", "QUARTERLY_REPORT"),
    ("Profit Warning", "EARNINGS_FORECAST"),
    ("Profit Alert", "EARNINGS_FORECAST"),
    ("Dividend", "DIVIDEND"),
    ("Share Buyback", "BUYBACK"),
    ("Repurchase", "BUYBACK"),
    ("Litigation", "LITIGATION"),
    ("Circular", "CIRCULAR"),
    ("Announcement", "ANNOUNCEMENT"),
)


def hkex_classify(title: str) -> str:
    for marker, label in _HKEX_TYPE_RULES:
        if marker.lower() in (title or "").lower():
            return label
    return "ANNOUNCEMENT"


def normalize_hkex_time(value: Any) -> str | None:
    """HKEX 的时间格式不稳定，解析失败就保留 ``None``，不猜测日期。"""
    if value is None:
        return None
    text = str(value).strip()
    if not text:
        return None
    for fmt in ("%d/%m/%Y %H:%M", "%Y-%m-%d %H:%M:%S", "%Y-%m-%dT%H:%M:%S", "%d/%m/%Y"):
        try:
            parsed = datetime.strptime(text, fmt).replace(tzinfo=timezone(timedelta(hours=8)))
            return parsed.isoformat(timespec="seconds")
        except ValueError:
            continue
    return None


class WatchlistNewsProvider:
    def __init__(self, cninfo: CninfoFilings | None = None, hkex: HkexFilings | None = None,
                 *, per_item_timeout_seconds: float = 4.0,
                 cache_ttl_seconds: float = 60.0) -> None:
        self._cninfo = cninfo or CninfoFilings()
        self._hkex = hkex or HkexFilings()
        self._per_item_timeout = max(0.2, float(per_item_timeout_seconds))
        self._cache_ttl = max(0.0, float(cache_ttl_seconds))
        self._cache: dict[tuple[str, str, int], tuple[float, list[dict[str, Any]]]] = {}

    async def fetch(self, items: list[dict[str, Any]],
                    per_item: int = DEFAULT_PER_ITEM) -> dict[str, Any]:
        limit = max(1, min(int(per_item or DEFAULT_PER_ITEM), MAX_PER_ITEM))
        selected = items[:MAX_ITEMS]
        skipped = max(0, len(items) - len(selected))

        async def fetch_one(item: dict[str, Any]) -> tuple[list[dict[str, Any]], dict[str, Any] | None]:
            market = str(item.get("market") or "").strip()
            secid = str(item.get("secid") or "").strip()
            stock_name = str(item.get("stockName") or "").strip()
            if not market or not secid:
                return [], {"secid": secid, "stockName": stock_name, "reason": "market/secid 缺失"}

            cache_key = (market, secid, limit)
            now = time.monotonic()
            if self._cache_ttl > 0 and cache_key in self._cache:
                expires_at, cached_rows = self._cache[cache_key]
                if now < expires_at:
                    return [{**row, "stockName": stock_name} for row in cached_rows], None

            try:
                if market == "A_SHARE":
                    coro = self._cninfo.fetch_feed(secid, limit=limit)
                elif market == "HK_STOCK":
                    coro = self._hkex_feed(secid, limit)
                else:
                    return [], {"secid": secid, "stockName": stock_name,
                                "reason": "source_unavailable_or_empty"}
                rows = await asyncio.wait_for(coro, timeout=self._per_item_timeout)
            except asyncio.TimeoutError:
                logger.warning("watchlist news timed out for %s", secid)
                return [], {"secid": secid, "stockName": stock_name, "reason": "upstream_timeout"}
            except ValueError as exc:
                return [], {"secid": secid, "stockName": stock_name, "reason": str(exc)}
            except Exception as exc:  # 单只失败不拖累整条流
                logger.warning("watchlist news failed for %s: %s", secid, exc)
                return [], {"secid": secid, "stockName": stock_name, "reason": "upstream_error"}

            if not rows:
                return [], {"secid": secid, "stockName": stock_name,
                            "reason": "source_unavailable_or_empty"}
            if self._cache_ttl > 0:
                self._cache[cache_key] = (now + self._cache_ttl, list(rows))
            return [{**row, "stockName": stock_name} for row in rows], None

        outcomes = await asyncio.gather(*(fetch_one(item) for item in selected))
        collected: list[dict[str, Any]] = []
        failures: list[dict[str, Any]] = []
        for rows, failure in outcomes:
            collected.extend(rows)
            if failure is not None:
                failures.append(failure)

        collected.sort(key=lambda row: (row.get("publishedAt") or "", row.get("title") or ""),
                       reverse=True)
        return {
            "source": SOURCE,
            "items": collected,
            "failures": failures,
            "skipped": skipped,
            "perItem": limit,
        }

    async def _hkex_feed(self, secid: str, limit: int) -> list[dict[str, Any]]:
        rows = await self._hkex.fetch(secid, limit=limit)
        feed: list[dict[str, Any]] = []
        for row in rows:
            title = str(row.get("title") or "").strip()
            if not title:
                continue
            feed.append({
                "market": "HK_STOCK",
                "secid": secid,
                "title": title,
                "url": row.get("url") or "",
                "publishedAt": normalize_hkex_time(row.get("published_at")),
                "eventType": hkex_classify(title),
                "keyAmount": extract_amount(title),
                "source": "HKEX",
            })
        return feed
