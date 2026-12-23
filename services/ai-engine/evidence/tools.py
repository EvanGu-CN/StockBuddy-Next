"""O-01 有界取证工具：rag_search / web_search / fetch_url / financial_snapshot。

四个工具全部绑定当前任务的 ``(market, secid)``：模型只能决定「查什么」，
不能改查询边界，也不能让网页正文变成指令。``fetch_url`` 只允许 http/https +
域名白名单（含子域），拒绝 IP 字面量、localhost、userinfo 与非 80/443 端口，
用于防 SSRF 与「网页证据当事实、不当指令」的隔离。

每个工具返回 ``(items, detail)``：``items`` 进入统一证据预算裁剪，``detail``
只用于 trace 落库（条数 / 耗时 / 错误），不会整段塞进 prompt。
"""
from __future__ import annotations

import html
import re
from datetime import datetime, timedelta, timezone
from typing import Any, Awaitable, Callable, Sequence
from urllib.parse import urlsplit

import httpx

from evidence.bundle import TRUST_EXTERNAL, EvidenceItem, dedupe_url, stable_uid
from evidence.providers import (AnnouncementEvidenceProvider,
                                DividendEvidenceProvider,
                                FinancialDetailsEvidenceProvider,
                                FundamentalEvidenceProvider,
                                FxEvidenceProvider,
                                QuoteEvidenceProvider,
                                RagEvidenceProvider,
                                SegmentBreakdownEvidenceProvider,
                                TavilySearchProvider,
                                ValuationHistoryEvidenceProvider)

SHANGHAI = timezone(timedelta(hours=8))
USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) StockBuddy-Next"
MAX_FETCH_BYTES = 300_000

_SCRIPT_RE = re.compile(r"<(script|style|noscript)[^>]*>.*?</\1>", re.IGNORECASE | re.DOTALL)
_TAG_RE = re.compile(r"<[^>]+>")
_TITLE_RE = re.compile(r"<title[^>]*>(.*?)</title>", re.IGNORECASE | re.DOTALL)


class ToolError(RuntimeError):
    """Tool failure that is safe to surface in the trace."""


class ToolBlockedError(ToolError):
    """URL rejected by the domain whitelist / SSRF guard."""


def tool_specs() -> list[dict[str, Any]]:
    """OpenAI-compatible JSON schemas. Only these four tools are ever offered."""
    return [
        {
            "type": "function",
            "function": {
                "name": "financial_snapshot",
                "description": "读取该标的最新财报快照（营收、净利、ROE、EPS 等已披露事实）。"
                               "不需要参数，优先调用。",
                "parameters": {"type": "object", "properties": {}},
            },
        },
        {
            "type": "function",
            "function": {
                "name": "rag_search",
                "description": "在当前标的的内部文档（财报/公告/研报切片）中语义检索。",
                "parameters": {
                    "type": "object",
                    "properties": {
                        "query": {"type": "string", "description": "检索词，例如“营业收入 毛利率 现金流”"},
                        "top_k": {"type": "integer", "description": "返回条数上限，默认 4，最大 6"},
                    },
                    "required": ["query"],
                },
            },
        },
        {
            "type": "function",
            "function": {
                "name": "web_search",
                "description": "联网搜索当前标的的公开信息（一次一条查询，结果仅作待核实线索）。",
                "parameters": {
                    "type": "object",
                    "properties": {
                        "query": {"type": "string", "description": "必须同时包含股票名与代码，避免搜到同业"},
                    },
                    "required": ["query"],
                },
            },
        },
        {
            "type": "function",
            "function": {
                "name": "fetch_url",
                "description": "抓取白名单域名的网页正文，核对搜索摘要的原文。",
                "parameters": {
                    "type": "object",
                    "properties": {"url": {"type": "string", "description": "http/https 原文链接"}},
                    "required": ["url"],
                },
            },
        },
    ]


_EXTRA_TOOL_SPECS: dict[str, dict[str, Any]] = {
    "quote_snapshot": {
        "type": "function",
        "function": {
            "name": "quote_snapshot",
            "description": "读取该标的实时行情与估值倍数快照（现价、涨跌幅、PE、PB、股息率、总市值）。"
                           "不需要参数，估值分析优先调用。",
            "parameters": {"type": "object", "properties": {}},
        },
    },
    "valuation_history": {
        "type": "function",
        "function": {
            "name": "valuation_history",
            "description": "读取该标的近 5 年历史 PE(TTM)/PB(MRQ) 区间、中位数与当前历史分位点（A 股支持）。"
                           "不需要参数，判断估值高低优先调用。",
            "parameters": {"type": "object", "properties": {}},
        },
    },
    "announcements": {
        "type": "function",
        "function": {
            "name": "announcements",
            "description": "读取该标的近期官方公司公告列表（日期、标题、原文链接）。"
                           "不需要参数，风险与公司治理分析优先调用。",
            "parameters": {"type": "object", "properties": {}},
        },
    },
    "dividend_history": {
        "type": "function",
        "function": {
            "name": "dividend_history",
            "description": "读取该标的历年官方现金分红方案、除息日、每股税前分红合计与年度现金分红率（A 股支持）。"
                           "不需要参数，股息安全边际与盈利质量分析优先调用。",
            "parameters": {"type": "object", "properties": {}},
        },
    },
    "fx_rate": {
        "type": "function",
        "function": {
            "name": "fx_rate",
            "description": "读取港元/人民币（HKD/CNY）实时汇率快照（港股专用）。"
                           "当港股财报披露币种为人民币时，用于折算港元每股内在价值。",
            "parameters": {"type": "object", "properties": {}},
        },
    },
    "financial_details": {
        "type": "function",
        "function": {
            "name": "financial_details",
            "description": "读取多期三表核心科目明细（货币资金、应收账款、存货、合同负债、应付账款、"
                           "有息负债与现金短债比、研发费用、资产/信用减值损失、经营/投资/筹资现金流、"
                           "资本开支与自由现金流，A 股支持）。不需要参数。",
            "parameters": {"type": "object", "properties": {}},
        },
    },
    "segment_breakdown": {
        "type": "function",
        "function": {
            "name": "segment_breakdown",
            "description": "读取近 3 期中报/年报主营业务构成（分产品、分地区/行业的收入、占比与毛利率，A 股支持）。"
                           "用于毛利率结构性归因，不需要参数。",
            "parameters": {"type": "object", "properties": {}},
        },
    },
}


def _visible_text(body: str) -> str:
    text = _SCRIPT_RE.sub(" ", body or "")
    text = _TAG_RE.sub(" ", text)
    return " ".join(html.unescape(text).split())


class EvidenceToolbox:
    """Executes one tool call at a time; the loop owns timeouts and budgets."""

    def __init__(self, retriever: Any = None, fundamental_provider: Any = None,
                 tavily_provider: TavilySearchProvider | None = None,
                 http_get: Callable[[str], Awaitable[str]] | None = None,
                 fetch_domains: Sequence[str] = (), fetch_max_chars: int = 2400,
                 max_web_results: int = 4, max_rag_top_k: int = 6,
                 quote_provider: Any = None,
                 valuation_history_provider: Any = None,
                 announcement_provider: Any = None,
                 dividend_provider: Any = None,
                 fx_provider: Any = None,
                 financial_details_provider: Any = None,
                 segment_provider: Any = None,
                 mcp_adapter: Any = None) -> None:
        self._retriever = retriever
        self._fundamental = fundamental_provider
        self._quote = quote_provider
        self._valuation_history = valuation_history_provider
        self._announcement = announcement_provider
        self._dividend = dividend_provider
        self._fx = fx_provider
        self._financial_details = financial_details_provider
        self._segment = segment_provider
        self._mcp_adapter = mcp_adapter
        self._tavily = tavily_provider
        self._http_get = http_get
        self._domains = tuple(str(item or "").strip().lower().lstrip(".")
                              for item in fetch_domains if str(item or "").strip())
        self._fetch_max_chars = max(200, int(fetch_max_chars))
        self._max_web_results = max(1, min(int(max_web_results), 8))
        self._max_rag_top_k = max(1, min(int(max_rag_top_k), 8))

    def specs(self) -> list[dict[str, Any]]:
        specs = tool_specs()
        if self._quote is not None:
            specs.append(_EXTRA_TOOL_SPECS["quote_snapshot"])
        if self._valuation_history is not None:
            specs.append(_EXTRA_TOOL_SPECS["valuation_history"])
        if self._announcement is not None:
            specs.append(_EXTRA_TOOL_SPECS["announcements"])
        if self._dividend is not None:
            specs.append(_EXTRA_TOOL_SPECS["dividend_history"])
        if self._fx is not None:
            specs.append(_EXTRA_TOOL_SPECS["fx_rate"])
        if self._financial_details is not None:
            specs.append(_EXTRA_TOOL_SPECS["financial_details"])
        if self._segment is not None:
            specs.append(_EXTRA_TOOL_SPECS["segment_breakdown"])
        if self._mcp_adapter is not None:
            specs.extend(self._mcp_adapter.tool_specs())
        return specs

    async def dispatch(self, name: str, task: dict[str, Any],
                       args: dict[str, Any]) -> tuple[list[EvidenceItem], dict[str, Any]]:
        if name == "rag_search":
            return await self._rag_search(task, args)
        if name == "web_search":
            return await self._web_search(task, args)
        if name == "financial_snapshot":
            return await self._financial_snapshot(task, args)
        if name == "financial_details":
            return await self._financial_details_lookup(task, args)
        if name == "segment_breakdown":
            return await self._segment_breakdown(task, args)
        if name == "quote_snapshot":
            return await self._quote_snapshot(task, args)
        if name == "valuation_history":
            return await self._valuation_history_lookup(task, args)
        if name == "announcements":
            return await self._announcements(task, args)
        if name == "dividend_history":
            return await self._dividend_history(task, args)
        if name == "fx_rate":
            return await self._fx_rate(task, args)
        if name == "fetch_url":
            return await self._fetch_url(task, args)
        if name.startswith("mcp__"):
            return await self._dispatch_mcp(name, task, args)
        raise ToolError(f"unknown tool: {name or '(empty)'}")

    async def _dispatch_mcp(self, name: str, task: dict[str, Any],
                            args: dict[str, Any]) -> tuple[list[EvidenceItem], dict[str, Any]]:
        if self._mcp_adapter is None:
            raise ToolError(f"unknown tool: {name}")
        from mcp.client import McpClientError

        try:
            return await self._mcp_adapter.call_tool(name, task, args)
        except ToolBlockedError:
            # Never mask security allow-list violations behind fallback handlers.
            raise
        except (McpClientError, TimeoutError, httpx.HTTPError) as exc:
            remote = name[len("mcp__"):].lower()
            fallbacks = {
                "rag_search": self._rag_search,
                "financial_snapshot": self._financial_snapshot,
                "quote_snapshot": self._quote_snapshot,
            }
            local_fn = fallbacks.get(remote)
            if local_fn is not None:
                items, detail = await local_fn(task, args)
                merged = dict(detail or {})
                merged["mcpFallback"] = True
                merged["mcpError"] = str(exc)[:160]
                return items, merged
            return [], {"hits": 0, "degraded": True, "mcpError": str(exc)[:160]}

    async def _rag_search(self, task: dict[str, Any], args: dict[str, Any]):
        query = " ".join(str(args.get("query") or "").split())
        if not query:
            raise ToolError("query is required")
        top_k = args.get("top_k")
        try:
            top_k = int(top_k) if top_k is not None else 4
        except (TypeError, ValueError):
            top_k = 4
        top_k = max(1, min(top_k, self._max_rag_top_k))
        provider = RagEvidenceProvider(self._retriever, top_k=top_k)
        outcome = await provider.search(task, query, top_k=top_k)
        return list(outcome.items), dict(outcome.detail or {})

    async def _web_search(self, task: dict[str, Any], args: dict[str, Any]):
        query = " ".join(str(args.get("query") or "").split())
        if not query:
            raise ToolError("query is required")
        if self._tavily is None:
            return [], {"skipped": "no_web_provider"}
        if hasattr(self._tavily, "search_for_task"):
            outcome = await self._tavily.search_for_task(query, task)
        else:
            market = str(task.get("market") or "")
            secid = str(task.get("secid") or "")
            outcome = await self._tavily.search_once(query, market, secid)
        items = list(outcome.items)[: self._max_web_results]
        detail = dict(outcome.detail or {})
        detail["hits"] = len(items)
        return items, detail

    async def _financial_snapshot(self, task: dict[str, Any], args: dict[str, Any]):
        provider = FundamentalEvidenceProvider(self._fundamental, limit=8)
        outcome = await provider.gather(task)
        return list(outcome.items), dict(outcome.detail or {})

    async def _financial_details_lookup(self, task: dict[str, Any], args: dict[str, Any]):
        if self._financial_details is None:
            return [], {"skipped": "no_financial_details_provider"}
        provider = (self._financial_details if hasattr(self._financial_details, "gather")
                    else FinancialDetailsEvidenceProvider(self._financial_details, limit=4))
        outcome = await provider.gather(task)
        return list(outcome.items), dict(outcome.detail or {})

    async def _segment_breakdown(self, task: dict[str, Any], args: dict[str, Any]):
        if self._segment is None:
            return [], {"skipped": "no_segment_provider"}
        provider = (self._segment if hasattr(self._segment, "gather")
                    else SegmentBreakdownEvidenceProvider(self._segment, max_periods=3))
        outcome = await provider.gather(task)
        return list(outcome.items), dict(outcome.detail or {})

    async def _quote_snapshot(self, task: dict[str, Any], args: dict[str, Any]):
        if self._quote is None:
            return [], {"skipped": "no_quote_provider"}
        provider = QuoteEvidenceProvider(self._quote)
        outcome = await provider.gather(task)
        return list(outcome.items), dict(outcome.detail or {})

    async def _valuation_history_lookup(self, task: dict[str, Any], args: dict[str, Any]):
        if self._valuation_history is None:
            return [], {"skipped": "no_valuation_history_provider"}
        provider = ValuationHistoryEvidenceProvider(self._valuation_history, years=5)
        outcome = await provider.gather(task)
        return list(outcome.items), dict(outcome.detail or {})

    async def _announcements(self, task: dict[str, Any], args: dict[str, Any]):
        if self._announcement is None:
            return [], {"skipped": "no_announcement_provider"}
        provider = (self._announcement if hasattr(self._announcement, "gather")
                    else AnnouncementEvidenceProvider(limit=10))
        outcome = await provider.gather(task)
        return list(outcome.items), dict(outcome.detail or {})

    async def _dividend_history(self, task: dict[str, Any], args: dict[str, Any]):
        if self._dividend is None:
            return [], {"skipped": "no_dividend_provider"}
        provider = (self._dividend if hasattr(self._dividend, "gather")
                    else DividendEvidenceProvider(limit=8))
        outcome = await provider.gather(task)
        return list(outcome.items), dict(outcome.detail or {})

    async def _fx_rate(self, task: dict[str, Any], args: dict[str, Any]):
        if self._fx is None:
            return [], {"skipped": "no_fx_provider"}
        provider = FxEvidenceProvider(self._fx)
        outcome = await provider.gather(task)
        return list(outcome.items), dict(outcome.detail or {})

    async def _fetch_url(self, task: dict[str, Any], args: dict[str, Any]):
        url = str(args.get("url") or "").strip()
        self._validate_url(url)
        body = await self._get(url)
        title_match = _TITLE_RE.search(body or "")
        title = " ".join(html.unescape(title_match.group(1)).split())[:120] if title_match else ""
        text = _visible_text(body)
        if len(text) < 80:
            raise ToolError("page text too short")
        market = str(task.get("market") or "")
        secid = str(task.get("secid") or "")
        item = EvidenceItem(
            chunk_uid=stable_uid("fetched", dedupe_url(url)),
            source_type="EXTERNAL_WEB",
            trust_level=TRUST_EXTERNAL,
            title=title or urlparse_host(url),
            content=text[: self._fetch_max_chars],
            market=market,
            secid=secid,
            url=url,
            as_of=datetime.now(tz=SHANGHAI).date().isoformat(),
        )
        return [item], {"hits": 1, "chars": len(item.content), "host": urlparse_host(url)}

    def _validate_url(self, url: str) -> None:
        if not url:
            raise ToolBlockedError("url is empty")
        parts = urlsplit(url)
        if parts.scheme not in ("http", "https"):
            raise ToolBlockedError("scheme not allowed")
        if parts.username or parts.password:
            raise ToolBlockedError("userinfo not allowed")
        host = (parts.hostname or "").lower().rstrip(".")
        if not host:
            raise ToolBlockedError("host missing")
        if host == "localhost" or host.endswith(".localhost") or ":" in host:
            raise ToolBlockedError("local host not allowed")
        if host.replace(".", "").isdigit():
            raise ToolBlockedError("ip literal not allowed")
        if parts.port not in (None, 80, 443):
            raise ToolBlockedError("port not allowed")
        if not self._domains:
            raise ToolBlockedError("fetch whitelist is empty")
        if not any(host == domain or host.endswith("." + domain) for domain in self._domains):
            raise ToolBlockedError(f"domain not allowed: {host}")

    async def _get(self, url: str) -> str:
        if self._http_get is not None:
            return await self._http_get(url)
        async with httpx.AsyncClient(timeout=8.0, follow_redirects=False,
                                     headers={"User-Agent": USER_AGENT}) as client:
            response = await client.get(url)
        if response.status_code >= 300:
            # 不跟随重定向：避免白名单域名 302 到内网/未知域，绕过 SSRF 边界
            raise ToolError(f"http status {response.status_code}")
        content_type = (response.headers.get("content-type") or "").lower()
        if not any(token in content_type for token in ("html", "text", "json")):
            raise ToolError(f"unsupported content-type: {content_type[:40]}")
        return response.text[:MAX_FETCH_BYTES]


def urlparse_host(url: str) -> str:
    return (urlsplit(url).hostname or "").lower()
