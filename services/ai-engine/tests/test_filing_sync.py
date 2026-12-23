"""Unit tests for FilingSyncService, periodic selection, max_pages cap, and internal endpoint."""
from __future__ import annotations

import asyncio

import pytest

from rag import filing_sync as filing_sync_module
from rag.filing_sync import (
    FilingSyncService,
    infer_fiscal_period,
    make_public_doc_uid,
    select_periodic_filings,
    validate_pdf_url,
)
from rag.hybrid_retriever import HybridRetriever
from rag.ingestor import InMemoryMetadataStore, Ingestor
from rag.table_chunker import ParsedChunk, parse_pdf_bytes


def _a_share_rows() -> list[dict]:
    return [
        {
            "title": "2026年三季度报告",
            "url": "https://static.cninfo.com.cn/finalpage/2026-10-21/q3.PDF",
            "publishedAt": "2026-10-21T00:00:00+08:00",
        },
        {
            "title": "2026年三季度报告（英文版）",
            "url": "https://static.cninfo.com.cn/finalpage/2026-10-21/q3-en.PDF",
            "publishedAt": "2026-10-21T00:00:00+08:00",
        },
        {
            "title": "关于召开2026年第三季度业绩说明会的公告",
            "url": "https://static.cninfo.com.cn/finalpage/2026-10-22/meeting.PDF",
            "publishedAt": "2026-10-22T00:00:00+08:00",
        },
        {
            "title": "2026年半年度报告",
            "url": "https://static.cninfo.com.cn/finalpage/2026-07-25/h1-full.PDF",
            "publishedAt": "2026-07-25T00:00:00+08:00",
        },
        {
            "title": "2026年半年度报告摘要",
            "url": "https://static.cninfo.com.cn/finalpage/2026-07-25/h1-summary.PDF",
            "publishedAt": "2026-07-25T00:00:00+08:00",
        },
        {
            "title": "2025年年度报告摘要",
            "url": "https://static.cninfo.com.cn/finalpage/2026-03-10/fy-summary.PDF",
            "publishedAt": "2026-03-10T00:00:00+08:00",
        },
        {
            "title": "2025年年度报告（更正版）",
            "url": "https://static.cninfo.com.cn/finalpage/2026-03-12/fy-corr.PDF",
            "publishedAt": "2026-03-12T00:00:00+08:00",
        },
    ]


def test_select_periodic_filings_filters_noise_and_prefers_h1_fy_summaries():
    selected = select_periodic_filings(_a_share_rows(), market="A_SHARE", max_docs=3)
    assert len(selected) == 3
    assert [item["source_type"] for item in selected] == [
        "QUARTERLY_REPORT",
        "INTERIM_REPORT",
        "ANNUAL_REPORT",
    ]
    assert selected[0]["fiscal_period"] == "2026Q3"
    assert selected[0]["url"].endswith("q3.PDF")
    assert selected[1]["fiscal_period"] == "2026H1"
    assert selected[1]["url"].endswith("h1-summary.PDF")
    assert selected[2]["fiscal_period"] == "2025A"
    assert selected[2]["url"].endswith("fy-summary.PDF")


def test_infer_fiscal_period_handles_unknown_titles_as_none():
    assert infer_fiscal_period("2026年第一季度报告", "QUARTERLY_REPORT") == "2026Q1"
    assert infer_fiscal_period("2026 Interim Report", "INTERIM_REPORT") == "2026H1"
    assert infer_fiscal_period("Annual Report 2025", "ANNUAL_REPORT") == "2025A"
    assert infer_fiscal_period("临时公告", "ANNUAL_REPORT") is None


def test_validate_pdf_url_enforces_whitelist():
    assert validate_pdf_url("https://static.cninfo.com.cn/finalpage/a.PDF").startswith("https://")
    assert validate_pdf_url("https://www1.hkexnews.hk/listedco/a.pdf").startswith("https://")
    for bad in (
        "https://evil.example.com/a.pdf",
        "https://127.0.0.1/a.pdf",
        "file:///etc/passwd",
        "https://user:pass@static.cninfo.com.cn/a.pdf",
        "https://static.cninfo.com.cn:8443/a.pdf",
    ):
        with pytest.raises(ValueError):
            validate_pdf_url(bad)


def test_parse_pdf_bytes_respects_max_pages_and_returns_total_pages(monkeypatch):
    import rag.table_chunker as tc

    class _FakePage:
        def __init__(self, n: int):
            self.page_number = n

        def extract_text(self):
            return f"第{self.page_number}页 营业收入 100 亿元"

        def extract_tables(self):
            return []

    class _FakePdf:
        def __init__(self):
            self.pages = [_FakePage(i) for i in range(1, 6)]

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    monkeypatch.setattr(tc.pdfplumber, "open", lambda _buf: _FakePdf())
    chunks, total = parse_pdf_bytes(b"%PDF-1.4 stub", "doc-x", max_pages=2)
    assert total == 5
    assert [c.page_no for c in chunks] == [1, 2]


async def test_filing_sync_is_idempotent_shared_and_fault_tolerant(monkeypatch):
    import rag.ingestor as ingestor_module

    seen_max_pages: list[int | None] = []

    def fake_parse(data: bytes, doc_uid: str, chunk_size: int = 500, overlap: int = 50,
                   max_pages: int | None = None):
        seen_max_pages.append(max_pages)
        return [ParsedChunk(f"{doc_uid}-p1-c0", "资产减值损失 17.1 亿元", 1, "附注", False, 10)], 12

    monkeypatch.setattr(ingestor_module, "parse_pdf_bytes", fake_parse)

    class _StubCninfo:
        async def fetch_periodic_reports(self, secid: str, limit: int = 20):
            return [
                {
                    "title": "2026年三季度报告",
                    "url": "https://static.cninfo.com.cn/finalpage/2026-10-21/q3.PDF",
                    "publishedAt": "2026-10-21T00:00:00+08:00",
                },
                {
                    "title": "2026年半年度报告摘要",
                    "url": "https://static.cninfo.com.cn/finalpage/2026-07-25/h1-summary.PDF",
                    "publishedAt": "2026-07-25T00:00:00+08:00",
                },
                {
                    "title": "2025年年度报告摘要",
                    "url": "https://evil.example.com/fy.PDF",  # rejected by host whitelist
                    "publishedAt": "2026-03-10T00:00:00+08:00",
                },
            ]

    downloads: list[str] = []

    async def fake_download(url: str) -> bytes:
        downloads.append(url)
        return b"%PDF-1.4 mock report bytes"

    store = InMemoryMetadataStore()
    retriever = HybridRetriever()
    ingestor = Ingestor(retriever, metadata_store=store)
    service = FilingSyncService(ingestor, cninfo=_StubCninfo(), http_get_bytes=fake_download)

    first = await service.sync(market="A_SHARE", secid="0.300750", stock_name="宁德时代",
                               max_docs=3, max_pages=30)
    assert first["ingestedCount"] == 2
    assert first["skippedCount"] == 0
    assert first["failedCount"] == 1
    assert len(downloads) == 2
    # Quarterly report parsed in full (None); interim report capped (30)
    assert seen_max_pages == [None, 30]
    for doc in store.documents.values():
        assert doc["user_id"] is None
        assert doc["status"] == "PARSED"

    # Search finds official shared doc for any user inside (market, secid)
    hits = retriever.search("资产减值", "A_SHARE", "0.300750", user_id=99)
    assert hits and "17.1" in hits[0]["content"]
    assert retriever.search("资产减值", "HK_STOCK", "116.03750", user_id=99) == []

    # Second sync skips already parsed docs without re-downloading
    second = await service.sync(market="A_SHARE", secid="0.300750", stock_name="宁德时代",
                                max_docs=3, max_pages=30)
    assert second["ingestedCount"] == 0
    assert second["skippedCount"] == 2
    assert len(downloads) == 2

    # Invalid scope rejected before any download
    with pytest.raises(ValueError):
        await service.sync(market="A_SHARE", secid="116.03750", stock_name="错配")


async def test_ensure_synced_short_circuits_when_official_docs_exist_and_handles_timeout():
    store = InMemoryMetadataStore()
    doc_uid = make_public_doc_uid("A_SHARE", "0.300750", "https://static.cninfo.com.cn/q3.PDF")
    store.upsert_document({
        "doc_uid": doc_uid, "user_id": None, "market": "A_SHARE", "secid": "0.300750",
        "stock_name": "宁德时代", "source_type": "QUARTERLY_REPORT", "title": "2026Q3",
        "status": "PARSED",
    })
    called = False

    class _NeverCninfo:
        async def fetch_periodic_reports(self, secid: str, limit: int = 20):
            nonlocal called
            called = True
            return []

    ingestor = Ingestor(HybridRetriever(), metadata_store=store)
    service = FilingSyncService(ingestor, cninfo=_NeverCninfo())
    res = await service.ensure_synced(market="A_SHARE", secid="0.300750", stock_name="宁德时代")
    assert res["alreadySynced"] is True
    assert called is False

    # Slow fetch on an unsynced stock degrades cleanly on timeout
    class _SlowCninfo:
        async def fetch_periodic_reports(self, secid: str, limit: int = 20):
            await asyncio.sleep(5.0)
            return []

    slow_service = FilingSyncService(
        Ingestor(HybridRetriever(), metadata_store=InMemoryMetadataStore()),
        cninfo=_SlowCninfo(),
    )
    timeout_res = await slow_service.ensure_synced(
        market="A_SHARE", secid="1.600519", stock_name="贵州茅台", timeout_seconds=0.1
    )
    assert timeout_res["ingestedCount"] == 0
    assert timeout_res.get("error") == "sync_timeout"


def test_sync_filings_endpoint_requires_hmac_and_returns_summary(client, signed, monkeypatch):
    unauthorized = client.post("/internal/v1/rag/sync-filings", json={
        "market": "A_SHARE", "secid": "0.300750", "stock_name": "宁德时代",
    })
    assert unauthorized.status_code == 401

    async def fake_sync(**kwargs):
        return {
            "market": kwargs["market"],
            "secid": kwargs["secid"],
            "stockName": kwargs["stock_name"],
            "totalAvailable": 2,
            "ingestedCount": 2,
            "skippedCount": 0,
            "failedCount": 0,
            "synced": [],
            "skipped": [],
            "failed": [],
            "elapsedMs": 120,
        }

    import json

    service = client.app.state.filing_sync_service
    monkeypatch.setattr(service, "sync", fake_sync)
    body = json.dumps({
        "market": "A_SHARE", "secid": "0.300750", "stock_name": "宁德时代", "max_docs": 2,
    }, ensure_ascii=False)
    headers = {**signed("POST", "/internal/v1/rag/sync-filings", body),
               "Content-Type": "application/json"}
    ok = client.post("/internal/v1/rag/sync-filings", content=body, headers=headers)
    assert ok.status_code == 200
    assert ok.json()["ingestedCount"] == 2
