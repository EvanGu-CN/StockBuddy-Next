"""Automated sync of official periodic reports (CNINFO / HKEX) into the shared RAG store.

Security and operational boundaries:

* strictly validates ``(market, secid)`` before any network call;
* downloads PDFs only from whitelisted official disclosure hosts without following
  redirects, capped at ``MAX_PDF_BYTES`` (15 MB) and validated as PDF bytes;
* stores synced disclosures with ``user_id=None`` (platform-shared official filings),
  never colliding with user-private PDFs;
* prefers concise ``摘要`` versions for interim/annual reports and bounds full-report
  parsing via ``max_pages`` so sync stays responsive; quarterly reports parse in full.
"""
from __future__ import annotations

import asyncio
import hashlib
import logging
import re
import time
from typing import Any, Awaitable, Callable
from urllib.parse import urlsplit

import httpx

from providers.cninfo_filings import CninfoFilings
from providers.hkex_filings import HkexFilings
from rag.hybrid_retriever import validate_scope
from rag.ingestor import Ingestor

logger = logging.getLogger("ai_engine.rag.filing_sync")

ALLOWED_PDF_HOSTS = frozenset({"static.cninfo.com.cn", "www1.hkexnews.hk"})
MAX_PDF_BYTES = 15 * 1024 * 1024
DEFAULT_MAX_DOCS = 3
MAX_DOCS_LIMIT = 5
DEFAULT_MAX_PAGES = 40
MAX_PAGES_LIMIT = 80
DEFAULT_DOWNLOAD_TIMEOUT = 15.0
USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) StockBuddy-Next"

_YEAR_RE = re.compile(r"(20\d{2})")
_A_SHARE_NOISE_MARKERS = (
    "英文",
    "更正",
    "补充",
    "取消",
    "提示性",
    "意见",
    "审计报告",
    "财务报告",
    "核查",
    "决议",
    "说明书",
    "说明会",
    "业绩快报",
    "业绩预告",
    "主要经营数据",
)
_HK_PERIODIC_MARKERS = (
    "annual report",
    "interim report",
    "quarterly",
    "annual results",
    "interim results",
    "年報",
    "年报",
    "中期報告",
    "中期报告",
    "季度",
)


def make_public_doc_uid(market: str, secid: str, url: str) -> str:
    """Deterministic public document id (<= 44 chars, fits VARCHAR(64))."""
    digest = hashlib.sha256(f"{market}|{secid}|{url}".encode("utf-8")).hexdigest()[:40]
    return f"pub-{digest}"


def validate_pdf_url(url: str) -> str:
    """Allow only official disclosure hosts over http/https (no IP/userinfo/custom port)."""
    cleaned = str(url or "").strip()
    if not cleaned:
        raise ValueError("PDF 链接为空")
    parts = urlsplit(cleaned)
    if parts.scheme not in ("http", "https"):
        raise ValueError(f"不允许的协议：{parts.scheme}")
    if parts.username or parts.password:
        raise ValueError("PDF 链接不允许包含认证信息")
    if parts.port not in (None, 80, 443):
        raise ValueError("PDF 链接不允许非标准端口")
    host = (parts.hostname or "").lower().rstrip(".")
    if host not in ALLOWED_PDF_HOSTS:
        raise ValueError(f"PDF 主机不在白名单：{host}")
    return cleaned


def infer_fiscal_period(title: str, source_type: str) -> str | None:
    """Derive canonical fiscal period (e.g. ``2026Q3``, ``2026H1``, ``2025A``); else ``None``."""
    text = str(title or "")
    match = _YEAR_RE.search(text)
    if not match:
        return None
    year = match.group(1)
    stype = str(source_type or "").upper()
    if stype == "QUARTERLY_REPORT":
        if "三季" in text or "第三季" in text or "q3" in text.lower():
            return f"{year}Q3"
        if "一季" in text or "第一季" in text or "q1" in text.lower():
            return f"{year}Q1"
        return None
    if stype == "INTERIM_REPORT":
        if "半年" in text or "中期" in text or "interim" in text.lower() or "h1" in text.lower():
            return f"{year}H1"
        return None
    if stype == "ANNUAL_REPORT":
        if "年度" in text or "年报" in text or "annual" in text.lower():
            return f"{year}A"
        return None
    return None


def _file_name_from_url(url: str, fallback: str) -> str:
    path = urlsplit(url).path or ""
    name = path.rsplit("/", 1)[-1].strip()
    return name[:120] if name else fallback


def _classify_a_share_periodic(title: str) -> str | None:
    if any(marker in title for marker in _A_SHARE_NOISE_MARKERS):
        return None
    if "季度报告" in title or "季报" in title:
        return "QUARTERLY_REPORT"
    if "半年度报告" in title or "中期报告" in title:
        return "INTERIM_REPORT"
    if "年度报告" in title or "年报" in title:
        return "ANNUAL_REPORT"
    return None


def _classify_hk_periodic(title: str) -> str | None:
    lower = title.lower()
    if "quarterly" in lower or "季度" in title:
        return "QUARTERLY_REPORT"
    if "interim" in lower or "中期" in title:
        return "INTERIM_REPORT"
    if "annual" in lower or "年報" in title or "年报" in title:
        return "ANNUAL_REPORT"
    return None


def select_periodic_filings(
    rows: list[dict[str, Any]], *, market: str, max_docs: int = DEFAULT_MAX_DOCS
) -> list[dict[str, Any]]:
    """Filter noise, keep the latest report per bucket, and prefer summaries for H1/FY."""
    limit = max(1, min(int(max_docs or DEFAULT_MAX_DOCS), MAX_DOCS_LIMIT))
    if market == "A_SHARE":
        buckets: dict[str, dict[str, Any]] = {}
        for row in rows or []:
            if not isinstance(row, dict):
                continue
            title = str(row.get("title") or "").strip()
            url = str(row.get("url") or "").strip()
            if not title or not url:
                continue
            source_type = _classify_a_share_periodic(title)
            if source_type is None:
                continue
            published_at = str(row.get("publishedAt") or row.get("published_at") or "").strip()
            fiscal_period = infer_fiscal_period(title, source_type)
            is_summary = "摘要" in title
            candidate = {
                "title": title,
                "url": url,
                "source_type": source_type,
                "fiscal_period": fiscal_period,
                "published_at": published_at,
                "is_summary": is_summary,
            }
            existing = buckets.get(source_type)
            if existing is None:
                buckets[source_type] = candidate
                continue
            # Prefer a newer period/publication date; within the same period prefer concise summary for H1/FY
            cand_date = published_at[:10]
            exist_date = existing["published_at"][:10]
            if cand_date > exist_date:
                buckets[source_type] = candidate
            elif cand_date == exist_date and source_type in ("INTERIM_REPORT", "ANNUAL_REPORT"):
                if is_summary and not existing["is_summary"]:
                    buckets[source_type] = candidate
            elif cand_date == exist_date and source_type == "QUARTERLY_REPORT":
                if not is_summary and existing["is_summary"]:
                    buckets[source_type] = candidate
        ordered = sorted(buckets.values(), key=lambda item: item["published_at"], reverse=True)
        return ordered[:limit]

    if market == "HK_STOCK":
        candidates: list[dict[str, Any]] = []
        seen_urls: set[str] = set()
        for row in rows or []:
            if not isinstance(row, dict):
                continue
            title = str(row.get("title") or "").strip()
            url = str(row.get("url") or "").strip()
            if not title or not url or url in seen_urls:
                continue
            if not urlsplit(url).path.lower().endswith(".pdf"):
                continue
            lower_title = title.lower()
            if not any(marker in lower_title or marker in title for marker in _HK_PERIODIC_MARKERS):
                continue
            source_type = _classify_hk_periodic(title)
            if source_type is None:
                continue
            published_at = str(row.get("published_at") or row.get("publishedAt") or "").strip()
            seen_urls.add(url)
            candidates.append({
                "title": title,
                "url": url,
                "source_type": source_type,
                "fiscal_period": infer_fiscal_period(title, source_type),
                "published_at": published_at,
                "is_summary": False,
            })
        candidates.sort(key=lambda item: item["published_at"], reverse=True)
        return candidates[:limit]

    return []


class FilingSyncService:
    """Downloads official periodic PDFs and idempotently ingests them as shared documents."""

    def __init__(
        self,
        ingestor: Ingestor,
        cninfo: CninfoFilings | None = None,
        hkex: HkexFilings | None = None,
        http_get_bytes: Callable[[str], Awaitable[bytes]] | None = None,
        download_timeout_seconds: float = DEFAULT_DOWNLOAD_TIMEOUT,
    ) -> None:
        self._ingestor = ingestor
        self._cninfo = cninfo or CninfoFilings()
        self._hkex = hkex or HkexFilings()
        self._http_get_bytes = http_get_bytes
        self._download_timeout = max(2.0, float(download_timeout_seconds))
        self._locks: dict[tuple[str, str], asyncio.Lock] = {}

    def _lock_for(self, market: str, secid: str) -> asyncio.Lock:
        key = (market, secid)
        lock = self._locks.get(key)
        if lock is None:
            lock = asyncio.Lock()
            self._locks[key] = lock
        return lock

    async def sync(
        self,
        *,
        market: str,
        secid: str,
        stock_name: str,
        max_docs: int = DEFAULT_MAX_DOCS,
        max_pages: int = DEFAULT_MAX_PAGES,
    ) -> dict[str, Any]:
        validate_scope(market, secid)
        safe_docs = max(1, min(int(max_docs or DEFAULT_MAX_DOCS), MAX_DOCS_LIMIT))
        safe_pages = max(5, min(int(max_pages or DEFAULT_MAX_PAGES), MAX_PAGES_LIMIT))
        started = time.perf_counter()

        async with self._lock_for(market, secid):
            if market == "A_SHARE":
                raw_rows = await self._cninfo.fetch_periodic_reports(secid, limit=20)
            else:
                raw_rows = await self._hkex.fetch(secid, limit=20)

            selected = select_periodic_filings(raw_rows, market=market, max_docs=safe_docs)
            synced: list[dict[str, Any]] = []
            skipped: list[dict[str, Any]] = []
            failed: list[dict[str, Any]] = []
            metadata_store = self._ingestor.metadata_store

            for item in selected:
                url = item["url"]
                title = item["title"]
                source_type = item["source_type"]
                fiscal_period = item["fiscal_period"]
                doc_uid = make_public_doc_uid(market, secid, url)
                try:
                    if hasattr(metadata_store, "has_parsed_document") and metadata_store.has_parsed_document(doc_uid):
                        skipped.append({
                            "docUid": doc_uid,
                            "title": title,
                            "sourceType": source_type,
                            "fiscalPeriod": fiscal_period,
                            "reason": "already_parsed",
                        })
                        continue

                    validated_url = validate_pdf_url(url)
                    pdf_bytes = await self._download_pdf(validated_url)
                    if not pdf_bytes or len(pdf_bytes) > MAX_PDF_BYTES:
                        raise ValueError("PDF 文件为空或超过 15MB 限制")
                    if not pdf_bytes.lstrip().startswith(b"%PDF-"):
                        raise ValueError("下载内容不是合法 PDF 文件")

                    # Quarterly reports are short (~10-25 pages): parse in full.
                    effective_max_pages = None if source_type == "QUARTERLY_REPORT" else safe_pages
                    file_name = _file_name_from_url(validated_url, f"{doc_uid}.pdf")
                    result = await asyncio.to_thread(
                        self._ingestor.ingest,
                        pdf_bytes,
                        market=market,
                        secid=secid,
                        user_id=None,
                        stock_name=stock_name or secid,
                        title=title,
                        source_type=source_type,
                        fiscal_period=fiscal_period,
                        file_name=file_name,
                        source_url=validated_url,
                        doc_uid=doc_uid,
                        max_pages=effective_max_pages,
                    )
                    synced.append({
                        "docUid": result.doc_uid,
                        "title": title,
                        "sourceType": source_type,
                        "fiscalPeriod": fiscal_period,
                        "pageCount": result.page_count,
                        "chunkCount": result.chunk_count,
                    })
                except Exception as exc:  # noqa: BLE001 - single filing fault must not abort batch
                    logger.warning("filing sync failed for %s %s (%s): %s", market, secid, title, exc)
                    failed.append({
                        "title": title,
                        "sourceType": source_type,
                        "fiscalPeriod": fiscal_period,
                        "error": str(exc)[:160] or type(exc).__name__,
                    })

            return {
                "market": market,
                "secid": secid,
                "stockName": stock_name,
                "totalAvailable": len(selected),
                "ingestedCount": len(synced),
                "skippedCount": len(skipped),
                "failedCount": len(failed),
                "synced": synced,
                "skipped": skipped,
                "failed": failed,
                "elapsedMs": int((time.perf_counter() - started) * 1000),
            }

    async def ensure_synced(
        self,
        *,
        market: str,
        secid: str,
        stock_name: str,
        max_docs: int = 2,
        max_pages: int = 30,
        timeout_seconds: float = 15.0,
    ) -> dict[str, Any]:
        """Fast idempotent warm-up used during multi-agent Phase 0 prefetch."""
        validate_scope(market, secid)
        metadata_store = self._ingestor.metadata_store
        if hasattr(metadata_store, "has_official_documents") and metadata_store.has_official_documents(market, secid):
            return {
                "market": market,
                "secid": secid,
                "alreadySynced": True,
                "ingestedCount": 0,
                "skippedCount": 0,
                "failedCount": 0,
            }
        try:
            res = await asyncio.wait_for(
                self.sync(
                    market=market,
                    secid=secid,
                    stock_name=stock_name,
                    max_docs=max_docs,
                    max_pages=max_pages,
                ),
                timeout=max(2.0, float(timeout_seconds)),
            )
            res["alreadySynced"] = False
            return res
        except asyncio.TimeoutError:
            logger.warning("ensure_synced timed out for %s %s (>%.1fs)", market, secid, timeout_seconds)
            return {
                "market": market,
                "secid": secid,
                "alreadySynced": False,
                "ingestedCount": 0,
                "error": "sync_timeout",
            }
        except Exception as exc:  # noqa: BLE001 - warm-up must never abort research
            logger.warning("ensure_synced failed for %s %s: %s", market, secid, exc)
            return {
                "market": market,
                "secid": secid,
                "alreadySynced": False,
                "ingestedCount": 0,
                "error": type(exc).__name__,
            }

    async def _download_pdf(self, url: str) -> bytes:
        validate_pdf_url(url)
        if self._http_get_bytes is not None:
            return await self._http_get_bytes(url)
        headers = {"User-Agent": USER_AGENT}
        host = (urlsplit(url).hostname or "").lower()
        if host.endswith("cninfo.com.cn"):
            headers["Referer"] = "https://www.cninfo.com.cn/"
        elif host.endswith("hkexnews.hk"):
            headers["Referer"] = "https://www1.hkexnews.hk/"
        async with httpx.AsyncClient(
            timeout=self._download_timeout, follow_redirects=False, headers=headers
        ) as client:
            response = await client.get(url)
        if response.status_code >= 300:
            raise ValueError(f"PDF 下载 HTTP {response.status_code}")
        content_type = (response.headers.get("content-type") or "").lower()
        data = response.content
        if "pdf" not in content_type and not data.lstrip().startswith(b"%PDF-"):
            raise ValueError(f"非 PDF 响应类型：{content_type[:40]}")
        if len(data) > MAX_PDF_BYTES:
            raise ValueError("PDF 文件超过 15MB 限制")
        return data
