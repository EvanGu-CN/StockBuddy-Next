"""四类证据来源适配器：RAG / 财报快照 / 公司公告 / 联网搜索（Tavily/Bocha/Serper/Brave）。

统一契约：``async gather(task) -> EvidenceOutcome``。每个 provider 自己吞掉异常并把
失败写进 ``detail``，绝不让单点故障中断整条估值任务（设计稿 §4/§5）。
"""
from __future__ import annotations

import asyncio
import json
import logging
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
from typing import Any, Awaitable, Callable
from urllib.parse import urlencode, urlparse

import httpx

from core.number_format import currency_label, format_amount_in_yi, period_label
from core.search_provider import (DEFAULT_SEARCH_ENDPOINTS, ResolvedSearchConfig,
                                  SearchProfileError)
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
            raw_title = _text(hit.get("document_title") or hit.get("title") or hit.get("file_name"))
            if raw_title in ("", "RAG 片段", "内部资料"):
                as_of_text = _text(hit.get("as_of")) or "日期未标注"
                page_no = hit.get("page_no")
                raw_title = (f"资料库文档（{as_of_text}，第 {page_no} 页）" if page_no is not None
                             else f"资料库文档（{as_of_text}）")
            items.append(EvidenceItem(
                chunk_uid=_text(hit.get("chunk_uid") or hit.get("chunkUid")) or stable_uid("rag", market, secid, content[:48]),
                source_type="RAG",
                trust_level=trust,
                title=raw_title,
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
        ("revenue", "营业收入"),
        ("netProfit", "归母净利润"),
        ("deductNetProfit", "扣非归母净利润"),
        ("roe", "ROE(%)"),
        ("eps", "EPS(元)"),
        ("bvps", "每股净资产(元)"),
        ("grossMargin", "毛利率(%)"),
        ("netMargin", "净利率(%)"),
        ("ocfPerShare", "每股经营现金流(元)"),
        ("ocfPerShareYoy", "经营现金流同比(%)"),
        ("ocfToNetProfit", "经营现金流/净利"),
        ("debtRatio", "资产负债率(%)"),
        ("taxRate", "实际税率(%)"),
        ("revenueYoy", "营收同比(%)"),
        ("profitYoy", "净利同比(%)"),
        ("deductProfitYoy", "扣非同比(%)"),
        ("qRevenueYoy", "单季营收同比(%)"),
        ("qProfitYoy", "单季净利同比(%)"),
        ("qProfitQoq", "单季净利环比(%)"),
        ("nbvLife", "寿险新业务价值"),
        ("nbvRate", "新业务价值率(%)"),
        ("earnedPremium", "已赚保费"),
        ("netRoi", "净投资收益率(%)"),
    )
    _YUAN_FIELDS = frozenset({"revenue", "netProfit", "deductNetProfit", "nbvLife", "earnedPremium"})

    def __init__(self, provider: Any, limit: int = 8) -> None:
        self._provider = provider
        self._limit = max(1, limit)

    @classmethod
    def _format_metric(cls, key: str, value: Any) -> str:
        raw = str(value).strip()
        if key in cls._YUAN_FIELDS:
            formatted = format_amount_in_yi(raw, unit="亿元")
            return formatted if formatted is not None else f"{raw}元"
        try:
            return str(Decimal(raw).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP))
        except (InvalidOperation, ValueError):
            return raw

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
            metrics = "，".join(
                f"{label}={self._format_metric(key, row[key])}"
                for key, label in self._FIELDS
                if row.get(key) not in (None, "")
            )
            if metrics:
                row_currency = row.get("currency") or (snapshot or {}).get("currency") or ""
                lines.append(
                    f"{row.get('reportDate')}（{period_label(row.get('reportType'))}，{currency_label(row_currency)}）：{metrics}"
                )
        if not lines:
            return EvidenceOutcome([], {"error": "fundamentals_empty"})

        latest = rows[0]
        trading_currency = _text((snapshot or {}).get("currency"))
        report_currency = _text(latest.get("currency")) or trading_currency
        if report_currency and trading_currency and report_currency != trading_currency:
            currency_suffix = (
                f"；财报披露币种={report_currency}；交易币种={trading_currency}"
                f"（注意：财报金额与每股指标按{report_currency}披露，估值输出须按汇率折算为{trading_currency}）"
            )
        else:
            currency_suffix = (
                f"；财报披露币种={report_currency or trading_currency}"
                f"；交易币种={trading_currency or report_currency}"
            )
        item = EvidenceItem(
            chunk_uid=stable_uid("fund", market, secid, latest.get("reportDate")),
            source_type="FUNDAMENTALS",
            trust_level=TRUST_FILED,
            title=f"{name or secid} 财报快照（最新报告期 {latest.get('reportDate')}）",
            content="；".join(lines) + currency_suffix,
            market=market,
            secid=secid,
            as_of=_text(latest.get("reportDate")) or None,
        )
        return EvidenceOutcome([item], {"hits": 1, "periods": len(lines)})


class FinancialDetailsEvidenceProvider(EvidenceProvider):
    """Multi-period A-share three-statement core line items condensed into one filed item."""

    name = "financial_details"
    timeout_seconds = 6.0

    _FIELDS = (
        ("monetaryFunds", "货币资金"),
        ("accountsReceivable", "应收账款"),
        ("noteAccountsReceivable", "应收票据及应收账款"),
        ("inventory", "存货"),
        ("prepayment", "预付款项"),
        ("contractLiab", "合同负债"),
        ("accountsPayable", "应付账款"),
        ("shortLoan", "短期借款"),
        ("noncurrentLiab1Y", "一年内到期非流动负债"),
        ("longLoan", "长期借款"),
        ("bondPayable", "应付债券"),
        ("leaseLiab", "租赁负债"),
        ("shortTermDebt", "短期有息负债合计"),
        ("interestBearingDebt", "有息负债合计"),
        ("cashToShortDebt", "现金短债比"),
        ("totalAssets", "总资产"),
        ("totalLiabilities", "总负债"),
        ("parentEquity", "归母净资产"),
        ("loanAdvance", "发放贷款及垫款"),
        ("acceptDeposit", "吸收存款"),
        ("researchExpense", "研发费用"),
        ("assetImpairmentIncome", "资产减值损失(负为损失)"),
        ("creditImpairmentIncome", "信用减值损失(负为损失)"),
        ("assetImpairmentLoss", "资产减值损失"),
        ("creditImpairmentLoss", "信用减值损失"),
        ("operatingCashFlow", "经营现金流净额"),
        ("investingCashFlow", "投资现金流净额"),
        ("financingCashFlow", "筹资现金流净额"),
        ("capex", "资本开支(构建长期资产)"),
        ("freeCashFlow", "自由现金流(经营现金流-资本开支)"),
    )
    _RATIO_FIELDS = frozenset({"cashToShortDebt"})

    def __init__(self, provider: Any, limit: int = 4) -> None:
        self._provider = provider
        self._limit = max(1, min(int(limit or 4), 6))

    @classmethod
    def _format_metric(cls, key: str, value: Any) -> str:
        raw = str(value).strip()
        if key in cls._RATIO_FIELDS:
            try:
                return f"{Decimal(raw).quantize(Decimal('0.01'), rounding=ROUND_HALF_UP)}倍"
            except (InvalidOperation, ValueError):
                return raw
        formatted = format_amount_in_yi(raw, unit="亿元")
        return formatted if formatted is not None else f"{raw}元"

    async def gather(self, task: dict[str, Any]) -> EvidenceOutcome:
        if self._provider is None:
            return EvidenceOutcome([], {"skipped": "no_financial_details_provider"})
        market, secid, name = _scope(task)
        if not market or not secid:
            return EvidenceOutcome([], {"error": "missing_scope"})
        if market != MARKET_A_SHARE:
            return EvidenceOutcome([], {"skipped": "unsupported_market"})
        try:
            payload = await self._provider.fetch(market, secid, limit=self._limit)
        except Exception as exc:  # noqa: BLE001
            logger.warning("financial details lookup failed: %s", exc)
            return EvidenceOutcome([], {"error": f"{type(exc).__name__}"})

        rows = [row for row in (payload or {}).get("items") or [] if isinstance(row, dict)]
        if not rows:
            reason = _text((payload or {}).get("error")) or "financial_details_unavailable"
            return EvidenceOutcome([], {"skipped": reason})

        lines: list[str] = []
        for row in rows[:self._limit]:
            metrics = "，".join(
                f"{label}={self._format_metric(key, row[key])}"
                for key, label in self._FIELDS
                if row.get(key) not in (None, "")
            )
            if metrics:
                row_currency = row.get("currency") or (payload or {}).get("currency") or "CNY"
                lines.append(
                    f"{row.get('reportDate')}（{period_label(row.get('reportType'))}，{currency_label(row_currency)}）：{metrics}"
                )
        if not lines:
            return EvidenceOutcome([], {"skipped": "financial_details_unavailable"})

        latest_date = _text(rows[0].get("reportDate"))
        org_type = _text((payload or {}).get("orgType"))
        header_note = f"机构口径={org_type}；" if org_type else ""
        footer = "（注：减值项目保留东财原始正负号口径；银行/保险/券商不计算企业有息负债与自由现金流）"
        item = EvidenceItem(
            chunk_uid=stable_uid("findet", market, secid, latest_date),
            source_type="FINANCIAL_DETAILS",
            trust_level=TRUST_FILED,
            title=f"{name or secid} 三表核心科目明细（最新报告期 {latest_date}）",
            content=header_note + "；".join(lines) + footer,
            market=market,
            secid=secid,
            as_of=latest_date or None,
        )
        return EvidenceOutcome([item], {"hits": 1, "periods": len(lines), "orgType": org_type or None})


class SegmentBreakdownEvidenceProvider(EvidenceProvider):
    """A-share main business breakdown (by product / region / industry) with gross margin."""

    name = "segment_breakdown"
    timeout_seconds = 5.0

    def __init__(self, provider: Any, max_periods: int = 3) -> None:
        self._provider = provider
        self._max_periods = max(1, min(int(max_periods or 3), 4))

    @staticmethod
    def _format_entries(entries: list[dict[str, Any]]) -> str:
        parts: list[str] = []
        for entry in entries:
            item_name = _text(entry.get("name"))
            if not item_name:
                continue
            rev = entry.get("revenue")
            rev_text = format_amount_in_yi(rev, unit="亿元") if rev not in (None, "") else None
            meta: list[str] = []
            if entry.get("revenueRatioPct") not in (None, ""):
                meta.append(f"占比{entry['revenueRatioPct']}%")
            if entry.get("grossMarginPct") not in (None, ""):
                meta.append(f"毛利率{entry['grossMarginPct']}%")
            detail = f"（{'，'.join(meta)}）" if meta else ""
            if rev_text is not None:
                parts.append(f"{item_name}：收入{rev_text}{detail}")
            elif meta:
                parts.append(f"{item_name}{detail}")
        return "、".join(parts)

    async def gather(self, task: dict[str, Any]) -> EvidenceOutcome:
        if self._provider is None:
            return EvidenceOutcome([], {"skipped": "no_segment_provider"})
        market, secid, name = _scope(task)
        if not market or not secid:
            return EvidenceOutcome([], {"error": "missing_scope"})
        if market != MARKET_A_SHARE:
            return EvidenceOutcome([], {"skipped": "unsupported_market"})
        try:
            payload = await self._provider.fetch(market, secid, max_periods=self._max_periods)
        except Exception as exc:  # noqa: BLE001
            logger.warning("segment breakdown lookup failed: %s", exc)
            return EvidenceOutcome([], {"error": f"{type(exc).__name__}"})

        periods = [p for p in (payload or {}).get("periods") or [] if isinstance(p, dict)]
        if not periods:
            reason = _text((payload or {}).get("error")) or "segment_breakdown_unavailable"
            return EvidenceOutcome([], {"skipped": reason})

        lines: list[str] = []
        for period in periods[:self._max_periods]:
            report_date = _text(period.get("reportDate"))
            report_type = period_label(period.get("reportType"))
            dim_parts: list[str] = []
            by_product = self._format_entries(list(period.get("byProduct") or []))
            by_region = self._format_entries(list(period.get("byRegion") or []))
            by_industry = self._format_entries(list(period.get("byIndustry") or []))
            if by_product:
                dim_parts.append(f"【按产品】{by_product}")
            elif by_industry:
                dim_parts.append(f"【按行业】{by_industry}")
            if by_region:
                dim_parts.append(f"【按地区】{by_region}")
            if dim_parts:
                lines.append(f"{report_date}（{report_type}）：" + " ".join(dim_parts))
        if not lines:
            return EvidenceOutcome([], {"skipped": "segment_breakdown_unavailable"})

        latest_date = _text(periods[0].get("reportDate"))
        note = "（注：A股分产品/分地区主营构成仅在中报与年报披露，季报不强制披露分部毛利率）"
        item = EvidenceItem(
            chunk_uid=stable_uid("seg", market, secid, latest_date),
            source_type="SEGMENT_BREAKDOWN",
            trust_level=TRUST_FILED,
            title=f"{name or secid} 主营业务构成与毛利率拆分（最新 {latest_date}）",
            content="；".join(lines) + note,
            market=market,
            secid=secid,
            as_of=latest_date or None,
        )
        return EvidenceOutcome([item], {"hits": 1, "periods": len(lines)})


class FxEvidenceProvider(EvidenceProvider):
    """HKD/CNY real-time FX snapshot for HK stocks reporting in CNY."""

    name = "fx"
    timeout_seconds = 3.0

    def __init__(self, fx_provider: Any) -> None:
        self._provider = fx_provider

    async def gather(self, task: dict[str, Any]) -> EvidenceOutcome:
        if self._provider is None:
            return EvidenceOutcome([], {"skipped": "no_fx_provider"})
        market, secid, _ = _scope(task)
        if not market or not secid:
            return EvidenceOutcome([], {"error": "missing_scope"})
        if market != MARKET_HK_STOCK:
            return EvidenceOutcome([], {"skipped": "not_needed_for_a_share"})
        try:
            payload = await self._provider.fetch("HKD", "CNY")
        except Exception as exc:  # noqa: BLE001
            logger.warning("fx evidence lookup failed: %s", exc)
            return EvidenceOutcome([], {"error": f"{type(exc).__name__}"})

        rate = _positive_decimal((payload or {}).get("rate"))
        if rate is None:
            return EvidenceOutcome([], {"error": str((payload or {}).get("error") or "fx_unavailable")})

        inv = (Decimal(1) / rate).quantize(Decimal("0.0001"), rounding=ROUND_HALF_UP)
        rate_str = rate.quantize(Decimal("0.0001"), rounding=ROUND_HALF_UP)
        as_of = _text((payload or {}).get("asOf"))[:19] or datetime.now(tz=SHANGHAI).date().isoformat()
        source = _text((payload or {}).get("source")) or "FX"
        item = EvidenceItem(
            chunk_uid=stable_uid("fx", market, secid, as_of),
            source_type="FX",
            trust_level=TRUST_FILED,
            title="港元/人民币实时汇率快照",
            content=(
                f"1 HKD = {rate_str} CNY（1 CNY ≈ {inv} HKD），时点={as_of}，来源={source}"
                "（供港股人民币财报折算港元每股内在价值使用）"
            ),
            market=market,
            secid=secid,
            as_of=as_of[:10] if len(as_of) >= 10 else as_of,
        )
        return EvidenceOutcome([item], {"hits": 1, "rate": str(rate_str), "source": source})


class QuoteEvidenceProvider(EvidenceProvider):
    """Read-only market quote snapshot used as a valuation scale anchor."""

    name = "quote"
    timeout_seconds = 3.0

    _FIELDS = (
        ("currency", "币种"),
        ("last", "现价"),
        ("changePct", "涨跌幅(%)"),
        ("pe", "市盈率(PE)"),
        ("pb", "市净率(PB)"),
        ("dividendYield", "股息率(%)"),
        ("marketCap", "总市值"),
        ("asOf", "行情时点"),
        ("source", "来源"),
    )

    def __init__(self, quote_provider: Any) -> None:
        self._provider = quote_provider

    async def gather(self, task: dict[str, Any]) -> EvidenceOutcome:
        if self._provider is None:
            return EvidenceOutcome([], {"skipped": "no_quote_provider"})
        market, secid, name = _scope(task)
        if not market or not secid:
            return EvidenceOutcome([], {"error": "missing_scope"})
        try:
            result = await self._provider.fetch([{"market": market, "secid": secid}])
        except Exception as exc:  # noqa: BLE001
            logger.warning("quote evidence lookup failed: %s", exc)
            return EvidenceOutcome([], {"error": f"{type(exc).__name__}"})

        items_list = (result or {}).get("items") or []
        snap = items_list[0] if items_list and isinstance(items_list[0], dict) else {}
        if snap.get("last") in (None, ""):
            return EvidenceOutcome([], {"error": str(snap.get("error") or "quote_unavailable")})

        def _fmt_quote_val(key: str, raw: Any) -> str:
            if key == "marketCap":
                formatted = format_amount_in_yi(raw, unit="亿元")
                return formatted if formatted is not None else str(raw)
            if key in ("last", "changePct", "pe", "pb", "dividendYield"):
                try:
                    return str(Decimal(str(raw).strip()).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP))
                except (InvalidOperation, ValueError):
                    return str(raw)
            return str(raw)

        parts = [f"{label}={_fmt_quote_val(key, snap[key])}" for key, label in self._FIELDS if snap.get(key) not in (None, "")]
        as_of = _text(snap.get("asOf"))[:10] or datetime.now(tz=SHANGHAI).date().isoformat()
        item = EvidenceItem(
            chunk_uid=stable_uid("quote", market, secid, as_of),
            source_type="QUOTE",
            trust_level=TRUST_FILED,
            title=f"{name or secid} 实时行情快照",
            content="，".join(parts) + "（只读市场参考快照，不得据此给出买卖分档）",
            market=market,
            secid=secid,
            as_of=as_of,
        )
        return EvidenceOutcome([item], {"hits": 1, "source": snap.get("source")})


def _positive_decimal(raw: Any) -> Decimal | None:
    if raw in (None, "", "-", "--"):
        return None
    try:
        val = Decimal(str(raw).strip())
    except (InvalidOperation, ValueError):
        return None
    return val if val > 0 else None


def _decimal_stats(values: list[Decimal]) -> dict[str, Decimal] | None:
    if not values:
        return None
    latest = values[0]
    ordered = sorted(values)
    n = len(ordered)
    mid = n // 2
    median = ordered[mid] if n % 2 == 1 else (ordered[mid - 1] + ordered[mid]) / Decimal(2)
    le_count = sum(1 for v in ordered if v <= latest)
    pct = (Decimal(le_count) * Decimal(100) / Decimal(n)).quantize(
        Decimal("0.1"), rounding=ROUND_HALF_UP)
    return {
        "count": Decimal(n),
        "latest": latest.quantize(Decimal("0.01"), rounding=ROUND_HALF_UP),
        "min": ordered[0].quantize(Decimal("0.01"), rounding=ROUND_HALF_UP),
        "median": median.quantize(Decimal("0.01"), rounding=ROUND_HALF_UP),
        "max": ordered[-1].quantize(Decimal("0.01"), rounding=ROUND_HALF_UP),
        "percentile": pct,
    }


class ValuationHistoryEvidenceProvider(EvidenceProvider):
    """5-year A-share daily PE(TTM)/PB(MRQ) range, median and percentile summary."""

    name = "valuation_history"
    timeout_seconds = 5.0

    def __init__(self, provider: Any, years: int = 5) -> None:
        self._provider = provider
        self._years = max(1, min(int(years or 5), 10))

    async def gather(self, task: dict[str, Any]) -> EvidenceOutcome:
        if self._provider is None:
            return EvidenceOutcome([], {"skipped": "no_valuation_history_provider"})
        market, secid, name = _scope(task)
        if not market or not secid:
            return EvidenceOutcome([], {"error": "missing_scope"})
        if market != MARKET_A_SHARE:
            return EvidenceOutcome([], {"skipped": "valuation_history_unavailable"})
        try:
            payload = await self._provider.fetch(market, secid, years=self._years)
        except Exception as exc:  # noqa: BLE001
            logger.warning("valuation history lookup failed: %s", exc)
            return EvidenceOutcome([], {"error": f"{type(exc).__name__}"})

        rows = [row for row in (payload or {}).get("items") or [] if isinstance(row, dict)]
        if not rows:
            return EvidenceOutcome(
                [], {"skipped": str((payload or {}).get("error") or "valuation_history_unavailable")})

        # Provider sorts newest-first; ensure deterministic order
        rows.sort(key=lambda row: _text(row.get("tradeDate")), reverse=True)
        latest_date = _text(rows[0].get("tradeDate"))
        oldest_date = _text(rows[-1].get("tradeDate"))

        pe_values = [v for row in rows if (v := _positive_decimal(row.get("peTtm"))) is not None]
        pb_values = [
            v for row in rows
            if (v := _positive_decimal(row.get("pb") if row.get("pb") is not None else row.get("pbMrq"))) is not None
        ]
        pe_stats = _decimal_stats(pe_values)
        pb_stats = _decimal_stats(pb_values)
        if pe_stats is None and pb_stats is None:
            return EvidenceOutcome([], {"skipped": "valuation_history_empty"})

        parts = [f"样本区间 {oldest_date} 至 {latest_date}（共 {len(rows)} 个交易日）"]
        if pe_stats is not None:
            parts.append(
                f"PE(TTM)：当前 {pe_stats['latest']} 倍，近{self._years}年区间 "
                f"{pe_stats['min']}~{pe_stats['max']} 倍，中位数 {pe_stats['median']} 倍，"
                f"历史分位 {pe_stats['percentile']}%（样本 {int(pe_stats['count'])} 日）"
            )
        if pb_stats is not None:
            parts.append(
                f"PB(MRQ)：当前 {pb_stats['latest']} 倍，近{self._years}年区间 "
                f"{pb_stats['min']}~{pb_stats['max']} 倍，中位数 {pb_stats['median']} 倍，"
                f"历史分位 {pb_stats['percentile']}%（样本 {int(pb_stats['count'])} 日）"
            )

        item = EvidenceItem(
            chunk_uid=stable_uid("valhist", market, secid, latest_date),
            source_type="VALUATION_HISTORY",
            trust_level=TRUST_FILED,
            title=f"{name or secid} 近{self._years}年历史估值分位（截至 {latest_date}）",
            content="；".join(parts) + "（基于东财日频估值序列确定性复算）",
            market=market,
            secid=secid,
            as_of=latest_date or None,
        )
        return EvidenceOutcome([item], {"hits": 1, "samples": len(rows), "asOf": latest_date})


DIVIDEND_HOST = "datacenter-web.eastmoney.com"
DIVIDEND_ENDPOINT = f"https://{DIVIDEND_HOST}/api/data/v1/get"


class DividendEvidenceProvider(EvidenceProvider):
    """Eastmoney official cash dividend history & annual payout ratio for A-shares."""

    name = "dividend"
    timeout_seconds = 5.0

    def __init__(self, http_get: Callable[[str], Awaitable[str]] | None = None,
                 timeout_seconds: float = 5.0, limit: int = 8) -> None:
        self.http_get = http_get
        self.timeout_seconds = timeout_seconds
        self._limit = max(1, min(int(limit), 12))

    async def gather(self, task: dict[str, Any]) -> EvidenceOutcome:
        market, secid, name = _scope(task)
        if not market or not secid:
            return EvidenceOutcome([], {"error": "missing_scope"})
        if market != MARKET_A_SHARE:
            return EvidenceOutcome([], {"skipped": "unsupported_market"})
        code = secid.split(".", 1)[-1]
        if not code:
            return EvidenceOutcome([], {"error": "missing_secid"})

        url = DIVIDEND_ENDPOINT + "?" + urlencode({
            "reportName": "RPT_SHAREBONUS_DET",
            "columns": "SECURITY_CODE,REPORT_DATE,IMPL_PLAN_PROFILE,PRETAX_BONUS_RMB,"
                       "EX_DIVIDEND_DATE,PLAN_NOTICE_DATE,ASSIGN_PROGRESS,BASIC_EPS",
            "filter": f'(SECURITY_CODE="{code}")',
            "pageNumber": "1",
            "pageSize": str(self._limit),
            "sortColumns": "REPORT_DATE",
            "sortTypes": "-1",
            "source": "WEB",
            "client": "WEB",
        })
        try:
            text = await self._get(url)
            rows = ((json.loads(text).get("result") or {}).get("data")) or []
        except Exception as exc:  # noqa: BLE001
            logger.warning("dividend evidence lookup failed: %s", exc)
            return EvidenceOutcome([], {"error": f"{type(exc).__name__}"})

        if not isinstance(rows, list) or not rows:
            return EvidenceOutcome([], {"skipped": "dividend_empty"})

        plan_lines: list[str] = []
        annual_dps: dict[str, Decimal] = {}
        annual_eps: dict[str, Decimal] = {}
        latest_date = ""
        for row in rows[:self._limit]:
            if not isinstance(row, dict):
                continue
            report_date = _text(row.get("REPORT_DATE"))[:10]
            if not report_date:
                continue
            if not latest_date or report_date > latest_date:
                latest_date = report_date
            year = report_date[:4]
            profile = _text(row.get("IMPL_PLAN_PROFILE")) or "无现金分红说明"
            progress = _text(row.get("ASSIGN_PROGRESS"))
            ex_date = _text(row.get("EX_DIVIDEND_DATE"))[:10]
            notice_date = _text(row.get("PLAN_NOTICE_DATE"))[:10]
            meta = " / ".join(p for p in (
                progress,
                f"除息日={ex_date}" if ex_date else "",
                f"公告日={notice_date}" if notice_date else "",
            ) if p)
            plan_lines.append(f"{report_date}：{profile}" + (f"（{meta}）" if meta else ""))

            per_10 = _positive_decimal(row.get("PRETAX_BONUS_RMB"))
            if per_10 is not None:
                dps = per_10 / Decimal(10)
                annual_dps[year] = annual_dps.get(year, Decimal(0)) + dps
            if report_date.endswith("-12-31"):
                eps = _positive_decimal(row.get("BASIC_EPS"))
                if eps is not None:
                    annual_eps[year] = eps

        if not plan_lines:
            return EvidenceOutcome([], {"skipped": "dividend_empty"})

        summary_parts: list[str] = []
        for year in sorted(annual_dps, reverse=True)[:2]:
            dps_rounded = annual_dps[year].quantize(Decimal("0.0001"), rounding=ROUND_HALF_UP).normalize()
            dps_text = f"{year}年度每股税前分红合计 {format(dps_rounded, 'f')} 元"
            if year in annual_eps and annual_eps[year] > 0:
                payout = (annual_dps[year] * Decimal(100) / annual_eps[year]).quantize(
                    Decimal("0.1"), rounding=ROUND_HALF_UP)
                dps_text += f"（年报基本EPS={annual_eps[year].quantize(Decimal('0.01'), rounding=ROUND_HALF_UP)}元，现金分红率约 {payout}%）"
            summary_parts.append(dps_text)

        content = (
            ("；".join(summary_parts) + "。" if summary_parts else "")
            + "历期分红明细：" + "；".join(plan_lines)
            + "（基于东财官方分红送转数据确定性计算，年度分红率=该报告年度已公告现金分红每股合计/年报基本EPS）"
        )
        item = EvidenceItem(
            chunk_uid=stable_uid("div", market, secid, latest_date or "latest"),
            source_type="DIVIDEND",
            trust_level=TRUST_FILED,
            title=f"{name or code} 现金分红方案与年度分红率（最新 {latest_date}）",
            content=content,
            market=market,
            secid=secid,
            url=f"https://data.eastmoney.com/yjfp/detail/{code}.html",
            as_of=latest_date or None,
        )
        return EvidenceOutcome([item], {"hits": 1, "records": len(plan_lines), "asOf": latest_date})

    async def _get(self, url: str) -> str:
        host = urlparse(url).hostname or ""
        if host != DIVIDEND_HOST:
            raise ValueError(f"dividend host not allowed: {host}")
        if self.http_get is not None:
            return await self.http_get(url)
        async with httpx.AsyncClient(timeout=self.timeout_seconds) as client:
            response = await client.get(url, headers={
                "User-Agent": USER_AGENT,
                "Referer": "https://data.eastmoney.com/",
            })
            response.raise_for_status()
            return response.text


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
    """Bounded multi-query web search supporting Tavily, Bocha, Serper, and Brave."""

    name = "tavily"
    timeout_seconds = 14.0

    def __init__(self, api_key: str | None, topic: str = "finance", max_results: int = 4,
                 max_queries: int | None = None, concurrency: int = 2,
                 query_timeout_seconds: float = 8.0, timeout_seconds: float = 14.0,
                 transport: httpx.AsyncBaseTransport | None = None,
                 config_resolver: Callable[[dict[str, Any]], Awaitable[ResolvedSearchConfig | None]] | None = None) -> None:
        self._api_key = _text(api_key)
        self._topic = _text(topic)
        self._max_results = max(1, min(int(max_results), 8))
        self._max_queries = max_queries
        self._concurrency = max(1, min(int(concurrency), 4))
        # 单条查询超时 vs 整包（多查询）超时分开，避免 4 条查询被 6 秒整包超时误杀
        self._query_timeout = max(1.0, float(query_timeout_seconds))
        self.timeout_seconds = max(self._query_timeout, float(timeout_seconds))
        self._transport = transport
        self._config_resolver = config_resolver

    @property
    def enabled(self) -> bool:
        return bool(self._api_key) or self._config_resolver is not None

    async def _resolve_config(self, task: dict[str, Any]) -> ResolvedSearchConfig | None:
        if self._config_resolver is not None:
            return await self._config_resolver(task)
        if not self._api_key:
            return None
        return ResolvedSearchConfig(
            provider_type="TAVILY",
            provider_name="env-tavily",
            api_base=DEFAULT_SEARCH_ENDPOINTS["TAVILY"],
            api_key=self._api_key,
            search_topic=self._topic,
            source="ENV",
        )

    async def gather(self, task: dict[str, Any]) -> EvidenceOutcome:
        try:
            config = await self._resolve_config(task)
        except SearchProfileError as exc:
            return EvidenceOutcome([], {"error": exc.code})
        if config is None or not _text(config.api_key):
            return EvidenceOutcome([], {"skipped": "no_api_key"})

        market, secid, _ = _scope(task)
        plan = build_query_plan(task, max_queries=self._max_queries)
        if not plan:
            return EvidenceOutcome([], {"skipped": "empty_query_plan"})

        semaphore = asyncio.Semaphore(self._concurrency)

        async def run_one(query: str) -> tuple[str, list[EvidenceItem], str | None, bool]:
            async with semaphore:
                try:
                    hits, downgraded = await asyncio.wait_for(
                        self._search_with_config(query, market, secid, config),
                        timeout=self._query_timeout,
                    )
                    return query, hits, None, downgraded
                except asyncio.TimeoutError:
                    return query, [], "timeout", False
                except Exception as exc:  # noqa: BLE001
                    logger.warning("web search (%s) failed: %s", config.provider_type, exc)
                    return query, [], f"{type(exc).__name__}", False

        results = await asyncio.gather(*(run_one(query) for query in plan))
        items: list[EvidenceItem] = []
        queries: list[dict[str, Any]] = []
        errors: list[str] = []
        degraded = False
        seen_urls: set[str] = set()
        for query, hits, error, downgraded in results:
            queries.append({"query": query, "hits": len(hits), "error": error})
            if error:
                errors.append(f"query:{error}")
            if downgraded:
                degraded = True
            for hit in hits:
                key = dedupe_url(hit.url)
                if key and key in seen_urls:
                    continue
                seen_urls.add(key)
                items.append(hit)
        detail: dict[str, Any] = {
            "hits": len(items),
            "queries": queries,
            "queriesPlanned": len(plan),
            "providerType": config.provider_type,
            "providerName": config.provider_name,
            "source": config.source,
        }
        if errors:
            detail["error"] = ",".join(sorted(set(errors)))
        if degraded:
            detail["degraded"] = True
        return EvidenceOutcome(items, detail)

    async def search_once(self, query: str, market: str, secid: str) -> EvidenceOutcome:
        """Single bounded query without user task context (kept for compatibility)."""
        return await self.search_for_task(query, {"market": market, "secid": secid})

    async def search_for_task(self, query: str, task: dict[str, Any]) -> EvidenceOutcome:
        """Single bounded query for the O-01 ``web_search`` tool using task user context."""
        try:
            config = await self._resolve_config(task)
        except SearchProfileError as exc:
            return EvidenceOutcome([], {"error": exc.code})
        if config is None or not _text(config.api_key):
            return EvidenceOutcome([], {"skipped": "no_api_key"})

        cleaned = " ".join(str(query or "").split())
        if not cleaned:
            return EvidenceOutcome([], {"error": "empty_query"})
        market, secid, _ = _scope(task)
        try:
            hits, downgraded = await asyncio.wait_for(
                self._search_with_config(cleaned, market, secid, config),
                timeout=self._query_timeout,
            )
        except asyncio.TimeoutError:
            return EvidenceOutcome([], {"error": "timeout", "query": cleaned})
        except Exception as exc:  # noqa: BLE001
            logger.warning("web tool search (%s) failed: %s", config.provider_type, exc)
            return EvidenceOutcome([], {"error": f"{type(exc).__name__}", "query": cleaned})
        detail: dict[str, Any] = {
            "hits": len(hits),
            "query": cleaned,
            "providerType": config.provider_type,
            "providerName": config.provider_name,
            "source": config.source,
        }
        if downgraded:
            detail["degraded"] = True
        return EvidenceOutcome(hits, detail)

    async def _search_with_config(
        self,
        query: str,
        market: str,
        secid: str,
        config: ResolvedSearchConfig,
    ) -> tuple[list[EvidenceItem], bool]:
        api_base = self._validate_endpoint(config.api_base)
        ptype = config.provider_type.upper()
        if ptype == "DEEPSEEK":
            return await self._search_deepseek(query, market, secid, api_base, config.api_key), False
        if ptype == "BAIDU":
            return await self._search_baidu(query, market, secid, api_base, config.api_key), False
        if ptype == "ZHIPU":
            return await self._search_zhipu(query, market, secid, api_base, config.api_key, config.search_topic), False
        if ptype == "ALIYUN_IQS":
            return await self._search_aliyun_iqs(query, market, secid, api_base, config.api_key, config.search_topic), False
        if ptype == "METASO":
            return await self._search_metaso(query, market, secid, api_base, config.api_key), False
        if ptype == "TAVILY":
            return await self._search_tavily(query, market, secid, api_base, config.api_key, config.search_topic)
        if ptype == "BOCHA":
            return await self._search_bocha(query, market, secid, api_base, config.api_key), False
        if ptype == "SERPER":
            return await self._search_serper(query, market, secid, api_base, config.api_key), False
        if ptype == "BRAVE":
            return await self._search_brave(query, market, secid, api_base, config.api_key), False
        raise RuntimeError(f"unsupported search provider: {ptype}")

    @staticmethod
    def _validate_endpoint(api_base: str) -> str:
        cleaned = _text(api_base)
        parsed = urlparse(cleaned)
        if parsed.scheme not in ("http", "https") or not parsed.hostname:
            raise ValueError(f"invalid search api_base: {cleaned}")
        return cleaned

    _LOW_QUALITY_TITLE_MARKERS = (
        "主力资金净流出",
        "主力资金净流入",
        "龙虎榜资金",
        "资金流向一览",
    )

    @staticmethod
    def _to_items(rows: list[Any], market: str, secid: str, *,
                  url_keys: tuple[str, ...] = ("url",),
                  title_keys: tuple[str, ...] = ("title",),
                  content_keys: tuple[str, ...] = ("content", "snippet")) -> list[EvidenceItem]:
        today = datetime.now(tz=SHANGHAI).date().isoformat()
        items: list[EvidenceItem] = []
        for row in rows:
            if not isinstance(row, dict):
                continue
            url = next((_text(row.get(k)) for k in url_keys if _text(row.get(k))), "")
            content = next((_text(row.get(k)) for k in content_keys if _text(row.get(k))), "")
            if not content and isinstance(row.get("extra_snippets"), list):
                content = " ".join(_text(s) for s in row["extra_snippets"] if _text(s))
            if not url or not content:
                continue
            title = next((_text(row.get(k)) for k in title_keys if _text(row.get(k))), "") or url
            items.append(EvidenceItem(
                chunk_uid=stable_uid("web", url),
                source_type="EXTERNAL_WEB",
                trust_level=TRUST_EXTERNAL,
                title=title,
                content=content,
                market=market,
                secid=secid,
                url=url,
                as_of=today,
            ))
        filtered = [
            item for item in items
            if not any(marker in item.title for marker in TavilySearchProvider._LOW_QUALITY_TITLE_MARKERS)
        ]
        return filtered or items

    async def _search_tavily(self, query: str, market: str, secid: str,
                             endpoint: str, api_key: str, topic: str) -> tuple[list[EvidenceItem], bool]:
        payload: dict[str, Any] = {
            "api_key": api_key,
            "query": query,
            "search_depth": "basic",
            "max_results": self._max_results,
            "include_answer": False,
            "include_raw_content": False,
        }
        if topic:
            payload["topic"] = topic

        downgraded = False
        body = await self._post_tavily(endpoint, payload)
        if body is None and topic:
            # 账户/版本不支持 topic=finance 时退化为 general，只降级一次并记录
            payload.pop("topic", None)
            downgraded = True
            body = await self._post_tavily(endpoint, payload)
        if body is None:
            raise RuntimeError("tavily request failed")

        items = self._to_items(list(body.get("results") or []), market, secid)
        return items, downgraded

    async def _post_tavily(self, endpoint: str, payload: dict[str, Any]) -> dict[str, Any] | None:
        async with httpx.AsyncClient(timeout=self._query_timeout, transport=self._transport) as client:
            response = await client.post(endpoint, json=payload)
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

    async def _search_deepseek(self, query: str, market: str, secid: str,
                               endpoint: str, api_key: str) -> list[EvidenceItem]:
        payload = {
            "query": query,
            "count": self._max_results,
            "need_content": False,
        }
        headers = {"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"}
        body = await self._request_json("POST", endpoint, json_body=payload, headers=headers, provider="deepseek")
        rows = body.get("results") or []
        return self._to_items(
            list(rows), market, secid,
            url_keys=("url",),
            title_keys=("title",),
            content_keys=("summary", "snippet", "content"),
        )

    async def _search_baidu(self, query: str, market: str, secid: str,
                            endpoint: str, api_key: str) -> list[EvidenceItem]:
        # 百度千帆 AI 搜索单条消息建议不超过 72 字符
        payload = {
            "messages": [{"role": "user", "content": query[:72]}],
            "search_source": "baidu_search_v2",
            "resource_type_filter": [{"type": "web", "top_k": self._max_results}],
        }
        headers = {"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"}
        body = await self._request_json("POST", endpoint, json_body=payload, headers=headers, provider="baidu")
        rows = body.get("references") or []
        return self._to_items(
            list(rows), market, secid,
            url_keys=("url",),
            title_keys=("title",),
            content_keys=("content", "web_anchor", "snippet"),
        )

    async def _search_zhipu(self, query: str, market: str, secid: str,
                            endpoint: str, api_key: str, search_engine: str) -> list[EvidenceItem]:
        payload = {
            "search_query": query,
            "search_engine": search_engine or "search_pro",
            "count": self._max_results,
            "content_size": "medium",
        }
        headers = {"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"}
        body = await self._request_json("POST", endpoint, json_body=payload, headers=headers, provider="zhipu")
        rows = body.get("search_result") or []
        return self._to_items(
            list(rows), market, secid,
            url_keys=("link", "url"),
            title_keys=("title",),
            content_keys=("content", "summary", "snippet"),
        )

    async def _search_aliyun_iqs(self, query: str, market: str, secid: str,
                                 endpoint: str, api_key: str, engine_type: str) -> list[EvidenceItem]:
        payload = {
            "query": query,
            "engineType": engine_type or "CNAuto",
            "contents": {
                "mainText": False,
                "markdownText": False,
                "summary": True,
                "rerankScore": True,
            },
            "advancedParams": {"numResults": self._max_results},
        }
        headers = {"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"}
        body = await self._request_json("POST", endpoint, json_body=payload, headers=headers, provider="aliyun_iqs")
        container = body.get("data") if isinstance(body.get("data"), dict) else body
        rows = (container.get("pageItems") or container.get("items") or []) if isinstance(container, dict) else []
        return self._to_items(
            list(rows), market, secid,
            url_keys=("url", "link"),
            title_keys=("title",),
            content_keys=("summary", "snippet", "mainText"),
        )

    async def _search_metaso(self, query: str, market: str, secid: str,
                             endpoint: str, api_key: str) -> list[EvidenceItem]:
        payload = {
            "q": query,
            "scope": "webpage",
            "size": self._max_results,
            "includeSummary": False,
            "conciseSnippet": True,
        }
        headers = {
            "Authorization": f"Bearer {api_key}",
            "Content-Type": "application/json",
            "Accept": "application/json",
        }
        body = await self._request_json("POST", endpoint, json_body=payload, headers=headers, provider="metaso")
        container = body.get("data") if isinstance(body.get("data"), dict) else body
        rows = (container.get("webpages") or container.get("results") or []) if isinstance(container, dict) else []
        return self._to_items(
            list(rows), market, secid,
            url_keys=("link", "url"),
            title_keys=("title",),
            content_keys=("snippet", "summary", "content"),
        )

    async def _search_bocha(self, query: str, market: str, secid: str,
                            endpoint: str, api_key: str) -> list[EvidenceItem]:
        payload = {
            "query": query,
            "freshness": "noLimit",
            "summary": True,
            "count": self._max_results,
        }
        headers = {"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"}
        body = await self._request_json("POST", endpoint, json_body=payload, headers=headers, provider="bocha")
        container = body.get("data") if isinstance(body.get("data"), dict) else body
        web_pages = (container.get("webPages") if isinstance(container, dict) else None) or {}
        rows = web_pages.get("value") if isinstance(web_pages, dict) else []
        return self._to_items(
            list(rows or []), market, secid,
            url_keys=("url",),
            title_keys=("name", "title"),
            content_keys=("summary", "snippet", "content"),
        )

    async def _search_serper(self, query: str, market: str, secid: str,
                             endpoint: str, api_key: str) -> list[EvidenceItem]:
        payload = {"q": query, "num": self._max_results}
        headers = {"X-API-KEY": api_key, "Content-Type": "application/json"}
        body = await self._request_json("POST", endpoint, json_body=payload, headers=headers, provider="serper")
        rows = body.get("organic") or []
        return self._to_items(
            list(rows), market, secid,
            url_keys=("link", "url"),
            title_keys=("title",),
            content_keys=("snippet", "content"),
        )

    async def _search_brave(self, query: str, market: str, secid: str,
                            endpoint: str, api_key: str) -> list[EvidenceItem]:
        params = {"q": query, "count": self._max_results}
        headers = {"X-Subscription-Token": api_key, "Accept": "application/json"}
        body = await self._request_json("GET", endpoint, params=params, headers=headers, provider="brave")
        web = body.get("web") if isinstance(body.get("web"), dict) else {}
        rows = web.get("results") or []
        return self._to_items(
            list(rows), market, secid,
            url_keys=("url",),
            title_keys=("title",),
            content_keys=("description", "snippet"),
        )

    async def _request_json(self, method: str, endpoint: str, *, provider: str,
                            json_body: dict[str, Any] | None = None,
                            params: dict[str, Any] | None = None,
                            headers: dict[str, str] | None = None) -> dict[str, Any]:
        async with httpx.AsyncClient(timeout=self._query_timeout, transport=self._transport) as client:
            response = await client.request(method, endpoint, json=json_body, params=params, headers=headers)
        if response.status_code >= 400:
            raise RuntimeError(f"{provider} status {response.status_code}: {response.text[:160]}")
        try:
            data = response.json()
        except ValueError as exc:
            raise RuntimeError(f"{provider} response is not json") from exc
        if not isinstance(data, dict):
            raise RuntimeError(f"{provider} response must be a json object")
        return data
