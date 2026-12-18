"""四类证据来源适配器：RAG / 财报快照 / 公司公告 / 联网搜索（Tavily）。

统一契约：``async gather(task) -> EvidenceOutcome``。每个 provider 自己吞掉异常并把
失败写进 ``detail``，绝不让单点故障中断整条估值任务（设计稿 §4/§5）。
"""
from __future__ import annotations

import asyncio
import json
import logging
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from typing import Any, Awaitable, Callable
from urllib.parse import urlencode, urlparse

import httpx

from evidence.bundle import (TRUST_EXTERNAL, TRUST_FILED, TRUST_USER_DOC,
                             EvidenceItem, dedupe_url, stable_uid)
from evidence.query_plan import build_query_plan

logger = logging.getLogger(__name__)

SHANGHAI = timezone(timedelta(hours=8))
MARKET_A_SHARE = "A_SHARE"
MARKET_HK_STOCK = "HK_STOCK"

ANNOUNCEMENT_HOST = "np-anotice-stock.eastmoney.com"
ANNOUNCEMENT_ENDPOINT = f"https://{ANNOUNCEMENT_HOST}/api/security/ann"
TAVILY_ENDPOINT = "https://api.tavily.com/search"

USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) StockBuddy-Next"

# O-05：官方披露类切片在证据排序中按「已披露事实」处理
_OFFICIAL_CHUNK_SOURCES = {"ANNUAL_REPORT", "INTERIM_REPORT", "QUARTERLY_REPORT", "ANNOUNCEMENT"}


@dataclass
class EvidenceOutcome:
    items: list[EvidenceItem] = field(default_factory=list)
    detail: dict[str, Any] = field(default_factory=dict)


class EvidenceProvider:
    """Base contract: a name, a per-provider deadline and a gather coroutine."""

    name = "provider"
    timeout_seconds = 4.0

    async def gather(self, task: dict[str, Any]) -> EvidenceOutcome:  # pragma: no cover - interface
        raise NotImplementedError


def _text(value: Any) -> str:
    return str(value or "").strip()


def _as_int(value: Any) -> int | None:
    try:
        return int(value)
    except (TypeError, ValueError):
        return None


def _scope(task: dict[str, Any]) -> tuple[str, str, str]:
    return (_text(task.get("market")), _text(task.get("secid")),
            _text(task.get("stockName") or task.get("stock_name")))


class RagEvidenceProvider(EvidenceProvider):
    """Strict ``(market, secid)`` scoped retrieval from the hybrid retriever."""

    name = "rag"
    timeout_seconds = 4.0

    def __init__(self, retriever: Any, top_k: int = 6) -> None:
        self._retriever = retriever
        self._top_k = max(1, top_k)

    async def gather(self, task: dict[str, Any]) -> EvidenceOutcome:
        if self._retriever is None:
            return EvidenceOutcome([], {"skipped": "no_retriever"})
        market, secid, name = _scope(task)
        query = f"{name} {secid.split('.', 1)[-1]} 财报 公告 估值 风险".strip()
        return await self.search(task, query, top_k=self._top_k)

    async def search(self, task: dict[str, Any], query: str,
                     top_k: int | None = None) -> EvidenceOutcome:
        """Scoped retrieval with a caller-supplied query (O-01 ``rag_search`` tool).

        ``(market, secid)`` always comes from the task, never from model-supplied
        arguments, so a tool call cannot escape the entity boundary.
        """
        if self._retriever is None:
            return EvidenceOutcome([], {"skipped": "no_retriever"})
        market, secid, _ = _scope(task)
        if not market or not secid:
            return EvidenceOutcome([], {"error": "missing_scope"})
        cleaned = " ".join(str(query or "").split())
        if not cleaned:
            return EvidenceOutcome([], {"error": "empty_query"})
        try:
            hits = await asyncio.to_thread(
                self._retriever.search, cleaned, market, secid,
                top_k=max(1, int(top_k or self._top_k)),
                user_id=_as_int(task.get("userId") or task.get("user_id")),
            )
        except Exception as exc:  # noqa: BLE001 - provider faults must not break the task
            logger.warning("rag evidence lookup failed: %s", exc)
            return EvidenceOutcome([], {"error": f"{type(exc).__name__}"})

        items = []
        for hit in hits or []:
            content = _text(hit.get("content") or hit.get("text"))
            if not content:
                continue
            # 官方年报/中报/季报/公告切片按「已披露事实」参与排序；普通上传文档仍为内部文档
            chunk_source = _text(hit.get("source_type")).upper()
            trust = TRUST_FILED if chunk_source in _OFFICIAL_CHUNK_SOURCES else TRUST_USER_DOC
            items.append(EvidenceItem(
                chunk_uid=_text(hit.get("chunk_uid") or hit.get("chunkUid")) or stable_uid("rag", market, secid, content[:48]),
                source_type="RAG",
                trust_level=trust,
                title=_text(hit.get("title") or "RAG 片段"),
                content=content,
                market=market,
                secid=secid,
                as_of=hit.get("as_of"),
            ))
        return EvidenceOutcome(items, {"hits": len(items), "query": cleaned})


class FundamentalEvidenceProvider(EvidenceProvider):
    """Latest report periods condensed into exactly one filed-fact evidence item."""

    name = "fundamentals"
    timeout_seconds = 5.0

    _FIELDS = (
        ("revenue", "营业收入(元)"),
        ("netProfit", "归母净利润(元)"),
        ("roe", "ROE(%)"),
        ("eps", "EPS(元)"),
        ("bvps", "每股净资产(元)"),
        ("revenueYoy", "营收同比(%)"),
        ("profitYoy", "净利同比(%)"),
    )

    def __init__(self, provider: Any, limit: int = 4) -> None:
        self._provider = provider
        self._limit = max(1, limit)

    async def gather(self, task: dict[str, Any]) -> EvidenceOutcome:
        if self._provider is None:
            return EvidenceOutcome([], {"skipped": "no_fundamental_provider"})
        market, secid, name = _scope(task)
        if not market or not secid:
            return EvidenceOutcome([], {"error": "missing_scope"})
        try:
            snapshot = await self._provider.fetch(market, secid, limit=self._limit)
        except Exception as exc:  # noqa: BLE001
            logger.warning("fundamental evidence lookup failed: %s", exc)
            return EvidenceOutcome([], {"error": f"{type(exc).__name__}"})

        rows = [row for row in (snapshot or {}).get("items") or [] if isinstance(row, dict)]
        if not rows:
            return EvidenceOutcome([], {"error": str((snapshot or {}).get("error") or "fundamentals_empty")})

        lines = []
        for row in rows[:self._limit]:
            metrics = "，".join(f"{label}={row[key]}" for key, label in self._FIELDS
                               if row.get(key) not in (None, ""))
            if metrics:
                lines.append(f"{row.get('reportDate')}({row.get('reportType')})：{metrics}")
        if not lines:
            return EvidenceOutcome([], {"error": "fundamentals_empty"})

        latest = rows[0]
        item = EvidenceItem(
            chunk_uid=stable_uid("fund", market, secid, latest.get("reportDate")),
            source_type="FUNDAMENTALS",
            trust_level=TRUST_FILED,
            title=f"{name or secid} 财报快照（最新报告期 {latest.get('reportDate')}）",
            content="；".join(lines) + f"；币种={ (snapshot or {}).get('currency') or '' }",
            market=market,
            secid=secid,
            as_of=_text(latest.get("reportDate")) or None,
        )
        return EvidenceOutcome([item], {"hits": 1, "periods": len(lines)})


class AnnouncementEvidenceProvider(EvidenceProvider):
    """Eastmoney announcement titles for A-share issuers (HK is reported as unsupported)."""

    name = "announcement"
    timeout_seconds = 4.0

    def __init__(self, http_get: Callable[[str], Awaitable[str]] | None = None,
                 timeout_seconds: float = 4.0, limit: int = 6) -> None:
        self.http_get = http_get
        self.timeout_seconds = timeout_seconds
        self._limit = max(1, limit)

    async def gather(self, task: dict[str, Any]) -> EvidenceOutcome:
        market, secid, name = _scope(task)
        if market != MARKET_A_SHARE:
            # 港股公告接口口径不同，本轮明确标记不支持，绝不猜数据
            return EvidenceOutcome([], {"skipped": "unsupported_market"})
        code = secid.split(".", 1)[-1]
        if not code:
            return EvidenceOutcome([], {"error": "missing_secid"})

        url = ANNOUNCEMENT_ENDPOINT + "?" + urlencode({
            "sr": -1, "page_size": 30, "page_index": 1, "ann_type": "A",
            "client_source": "web", "stock_list": code, "f_node": 0, "s_node": 0,
        })
        try:
            text = await self._get(url)
            rows = ((json.loads(text).get("data") or {}).get("list")) or []
        except Exception as exc:  # noqa: BLE001
            logger.warning("announcement evidence lookup failed: %s", exc)
            return EvidenceOutcome([], {"error": f"{type(exc).__name__}"})

        items: list[EvidenceItem] = []
        for row in rows:
            if not isinstance(row, dict):
                continue
            title = _text(row.get("title"))
            if not title:
                continue
            date = _text(row.get("notice_date"))[:10]
            art = _text(row.get("art_code"))
            detail_url = (f"https://data.eastmoney.com/notices/detail/{code}/{art}.html"
                          if art else f"https://data.eastmoney.com/notices/stock/{code}.html")
            items.append(EvidenceItem(
                chunk_uid=stable_uid("ann", code, art or title, date),
                source_type="ANNOUNCEMENT",
                trust_level=TRUST_FILED,
                title=title,
                content=f"{name or code} 公告（{date}）：{title}",
                market=market,
                secid=secid,
                url=detail_url,
                as_of=date or None,
            ))
            if len(items) >= self._limit:
                break
        return EvidenceOutcome(items, {"hits": len(items)})

    async def _get(self, url: str) -> str:
        host = urlparse(url).hostname or ""
        if host != ANNOUNCEMENT_HOST:
            raise ValueError(f"announcement host not allowed: {host}")
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self.timeout_seconds) as client:
            response = await client.get(url, headers={"User-Agent": USER_AGENT,
                                                      "Referer": "https://data.eastmoney.com/"})
            response.raise_for_status()
            return response.text


class TavilySearchProvider(EvidenceProvider):
    """Bounded multi-query web search (QUICK 2 / COMPREHENSIVE 4, see query_plan)."""

    name = "tavily"
    timeout_seconds = 14.0

    def __init__(self, api_key: str | None, topic: str = "finance", max_results: int = 4,
                 max_queries: int | None = None, concurrency: int = 2,
                 query_timeout_seconds: float = 8.0, timeout_seconds: float = 14.0,
                 transport: httpx.AsyncBaseTransport | None = None) -> None:
        self._api_key = _text(api_key)
        self._topic = _text(topic)
        self._max_results = max(1, min(int(max_results), 8))
        self._max_queries = max_queries
        self._concurrency = max(1, min(int(concurrency), 4))
        # 单条查询超时 vs 整包（多查询）超时分开，避免 4 条查询被 6 秒整包超时误杀
        self._query_timeout = max(1.0, float(query_timeout_seconds))
        self.timeout_seconds = max(self._query_timeout, float(timeout_seconds))
        self._transport = transport
        self._topic_downgraded = False

    @property
    def enabled(self) -> bool:
        return bool(self._api_key)

    async def gather(self, task: dict[str, Any]) -> EvidenceOutcome:
        if not self.enabled:
            return EvidenceOutcome([], {"skipped": "no_api_key"})
        self._topic_downgraded = False
        market, secid, _ = _scope(task)
        plan = build_query_plan(task, max_queries=self._max_queries)
        if not plan:
            return EvidenceOutcome([], {"skipped": "empty_query_plan"})

        semaphore = asyncio.Semaphore(self._concurrency)

        async def run_one(query: str) -> tuple[str, list[EvidenceItem], str | None]:
            async with semaphore:
                try:
                    hits = await asyncio.wait_for(
                        self._search(query, market, secid), timeout=self._query_timeout)
                    return query, hits, None
                except asyncio.TimeoutError:
                    return query, [], "timeout"
                except Exception as exc:  # noqa: BLE001
                    logger.warning("tavily search failed: %s", exc)
                    return query, [], f"{type(exc).__name__}"

        results = await asyncio.gather(*(run_one(query) for query in plan))
        items: list[EvidenceItem] = []
        queries: list[dict[str, Any]] = []
        errors: list[str] = []
        degraded = False
        seen_urls: set[str] = set()
        for query, hits, error in results:
            queries.append({"query": query, "hits": len(hits), "error": error})
            if error:
                errors.append(f"query:{error}")
            for hit in hits:
                key = dedupe_url(hit.url)
                if key and key in seen_urls:
                    continue
                seen_urls.add(key)
                items.append(hit)
        if getattr(self, "_topic_downgraded", False):
            degraded = True
        detail: dict[str, Any] = {"hits": len(items), "queries": queries, "queriesPlanned": len(plan)}
        if errors:
            detail["error"] = ",".join(sorted(set(errors)))
        if degraded:
            detail["degraded"] = True
        return EvidenceOutcome(items, detail)

    async def search_once(self, query: str, market: str, secid: str) -> EvidenceOutcome:
        """Single bounded query for the O-01 ``web_search`` tool (no query plan)."""
        if not self.enabled:
            return EvidenceOutcome([], {"skipped": "no_api_key"})
        cleaned = " ".join(str(query or "").split())
        if not cleaned:
            return EvidenceOutcome([], {"error": "empty_query"})
        self._topic_downgraded = False
        try:
            hits = await asyncio.wait_for(self._search(cleaned, market, secid),
                                          timeout=self._query_timeout)
        except asyncio.TimeoutError:
            return EvidenceOutcome([], {"error": "timeout", "query": cleaned})
        except Exception as exc:  # noqa: BLE001
            logger.warning("tavily tool search failed: %s", exc)
            return EvidenceOutcome([], {"error": f"{type(exc).__name__}", "query": cleaned})
        detail: dict[str, Any] = {"hits": len(hits), "query": cleaned}
        if getattr(self, "_topic_downgraded", False):
            detail["degraded"] = True
        return EvidenceOutcome(hits, detail)

    async def _search(self, query: str, market: str, secid: str) -> list[EvidenceItem]:
        payload: dict[str, Any] = {
            "api_key": self._api_key,
            "query": query,
            "search_depth": "basic",
            "max_results": self._max_results,
            "include_answer": False,
            "include_raw_content": False,
        }
        if self._topic:
            payload["topic"] = self._topic

        body = await self._post(payload)
        if body is None and self._topic:
            # 账户/版本不支持 topic=finance 时退化为 general，只降级一次并记录
            payload.pop("topic", None)
            self._topic_downgraded = True
            body = await self._post(payload)
        if body is None:
            raise RuntimeError("tavily request failed")

        today = datetime.now(tz=SHANGHAI).date().isoformat()
        items: list[EvidenceItem] = []
        for row in body.get("results") or []:
            if not isinstance(row, dict):
                continue
            url = _text(row.get("url"))
            content = _text(row.get("content") or row.get("snippet"))
            if not url or not content:
                continue
            items.append(EvidenceItem(
                chunk_uid=stable_uid("web", url),
                source_type="EXTERNAL_WEB",
                trust_level=TRUST_EXTERNAL,
                title=_text(row.get("title")) or url,
                content=content,
                market=market,
                secid=secid,
                url=url,
                as_of=today,
            ))
        return items

    async def _post(self, payload: dict[str, Any]) -> dict[str, Any] | None:
        async with httpx.AsyncClient(timeout=self._query_timeout, transport=self._transport) as client:
            response = await client.post(TAVILY_ENDPOINT, json=payload)
        if response.status_code >= 500 or response.status_code == 429:
            raise RuntimeError(f"tavily status {response.status_code}")
        if response.status_code >= 400:
            if payload.get("topic"):
                return None
            raise RuntimeError(f"tavily status {response.status_code}: {response.text[:160]}")
        try:
            return response.json()
        except ValueError as exc:
            raise RuntimeError("tavily response is not json") from exc
