"""Idempotent RAG ingestion: PDF -> table-aware chunks -> rag_* metadata + vector store."""
from __future__ import annotations

import hashlib
import logging
from dataclasses import dataclass, field
from datetime import datetime
from typing import Any

from rag.hybrid_retriever import HybridRetriever, validate_scope
from rag.table_chunker import ParsedChunk, parse_pdf_bytes

logger = logging.getLogger("ai_engine.rag.ingestor")

_ALLOWED_SOURCE_TYPES = {
    "ANNUAL_REPORT", "INTERIM_REPORT", "QUARTERLY_REPORT", "ANNOUNCEMENT", "OTHER",
}


@dataclass
class IngestResult:
    doc_uid: str
    page_count: int
    chunk_count: int
    chunk_uids: list[str] = field(default_factory=list)


class InMemoryMetadataStore:
    """Metadata fallback used when MySQL is not wired (unit tests / local runs)."""

    def __init__(self) -> None:
        self.documents: dict[str, dict[str, Any]] = {}
        self.chunks: dict[str, list[ParsedChunk]] = {}

    def upsert_document(self, document: dict[str, Any]) -> None:
        existing = self.documents.get(document["doc_uid"])
        self.documents[document["doc_uid"]] = {**existing, **document} if existing else dict(document)

    def replace_chunks(self, doc_uid: str, chunks: list[ParsedChunk]) -> None:
        self.chunks[doc_uid] = list(chunks)

    def has_parsed_document(self, doc_uid: str) -> bool:
        doc = self.documents.get(doc_uid)
        return bool(doc and doc.get("status") == "PARSED")

    def has_official_documents(self, market: str, secid: str) -> bool:
        return any(
            doc.get("market") == market
            and doc.get("secid") == secid
            and doc.get("user_id") is None
            and doc.get("status") == "PARSED"
            for doc in self.documents.values()
        )


class MySqlMetadataStore:
    """Writes ``rag_documents`` / ``rag_chunks_meta`` with parameterized SQL only."""

    def __init__(self, connection_factory: Any) -> None:
        self._connection_factory = connection_factory

    def upsert_document(self, document: dict[str, Any]) -> None:
        sql = (
            "INSERT INTO rag_documents "
            "(doc_uid, user_id, market, secid, stock_name, fiscal_period, source_type, title, "
            " source_url, file_name, file_hash, page_count, status) "
            "VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s) "
            "ON DUPLICATE KEY UPDATE stock_name=VALUES(stock_name), fiscal_period=VALUES(fiscal_period), "
            "source_type=VALUES(source_type), title=VALUES(title), file_name=VALUES(file_name), "
            "file_hash=VALUES(file_hash), page_count=VALUES(page_count), status=VALUES(status)"
        )
        params = (
            document["doc_uid"], document.get("user_id"), document["market"], document["secid"],
            document["stock_name"], document.get("fiscal_period"), document["source_type"],
            document["title"], document.get("source_url"), document.get("file_name"),
            document.get("file_hash"), document.get("page_count"), document.get("status", "PARSED"),
        )
        with self._connection_factory() as connection:
            with connection.cursor() as cursor:
                cursor.execute(sql, params)

    def replace_chunks(self, doc_uid: str, chunks: list[ParsedChunk]) -> None:
        with self._connection_factory() as connection:
            with connection.cursor() as cursor:
                cursor.execute("DELETE FROM rag_chunks_meta WHERE doc_uid = %s", (doc_uid,))
                cursor.executemany(
                    "INSERT INTO rag_chunks_meta "
                    "(chunk_uid, doc_uid, market, secid, fiscal_period, source_type, is_table, "
                    " section_path, page_no, content, token_count) "
                    "VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)",
                    [
                        (chunk.chunk_uid, doc_uid, chunk.market, chunk.secid, chunk.fiscal_period,
                         chunk.source_type, 1 if chunk.is_table else 0, chunk.section_path,
                         chunk.page_no, chunk.content, chunk.token_count)
                        for chunk in chunks
                    ],
                )

    def has_parsed_document(self, doc_uid: str) -> bool:
        sql = "SELECT 1 FROM rag_documents WHERE doc_uid = %s AND status = 'PARSED' LIMIT 1"
        try:
            with self._connection_factory() as connection:
                with connection.cursor() as cursor:
                    cursor.execute(sql, (doc_uid,))
                    return cursor.fetchone() is not None
        except Exception as exc:
            logger.warning("mysql has_parsed_document failed: %s", exc)
            return False

    def has_official_documents(self, market: str, secid: str) -> bool:
        sql = (
            "SELECT 1 FROM rag_documents "
            "WHERE market = %s AND secid = %s AND user_id IS NULL AND status = 'PARSED' "
            "LIMIT 1"
        )
        try:
            with self._connection_factory() as connection:
                with connection.cursor() as cursor:
                    cursor.execute(sql, (market, secid))
                    return cursor.fetchone() is not None
        except Exception as exc:
            logger.warning("mysql has_official_documents failed: %s", exc)
            return False

    def search_ngram(self, query: str, *, market: str, secid: str,
                     user_id: int | None = None, limit: int = 20) -> list[dict[str, Any]]:
        """Sparse recall via MySQL FULLTEXT(ngram) strictly scoped to (market, secid)."""
        cleaned = " ".join(str(query or "").split())
        if not cleaned:
            return []
        sql = (
            "SELECT c.chunk_uid, c.content, c.market, c.secid, d.user_id, c.source_type, "
            "       c.fiscal_period, c.is_table, c.page_no, c.section_path, "
            "       d.doc_uid, d.title AS document_title, d.file_name, d.source_url, "
            "       MATCH(c.content) AGAINST(%s IN NATURAL LANGUAGE MODE) AS ft_score "
            "FROM rag_chunks_meta c "
            "INNER JOIN rag_documents d ON d.doc_uid = c.doc_uid "
            "WHERE c.market = %s AND c.secid = %s "
            "  AND (%s IS NULL OR d.user_id IS NULL OR d.user_id = %s) "
            "  AND MATCH(c.content) AGAINST(%s IN NATURAL LANGUAGE MODE) > 0 "
            "ORDER BY ft_score DESC, c.id ASC "
            "LIMIT %s"
        )
        safe_limit = max(1, min(int(limit), 100))
        try:
            with self._connection_factory() as connection:
                with connection.cursor() as cursor:
                    cursor.execute(sql, (cleaned, market, secid, user_id, user_id, cleaned, safe_limit))
                    rows = cursor.fetchall() or []
            results: list[dict[str, Any]] = []
            for row in rows:
                if isinstance(row, dict):
                    item = dict(row)
                else:
                    item = {
                        "chunk_uid": row[0], "content": row[1], "market": row[2],
                        "secid": row[3], "user_id": row[4], "source_type": row[5],
                        "fiscal_period": row[6], "is_table": bool(row[7]),
                        "page_no": row[8], "section_path": row[9],
                        "doc_uid": row[10], "document_title": row[11],
                        "file_name": row[12], "source_url": row[13],
                        "ft_score": float(row[14] or 0.0),
                    }
                item["is_table"] = bool(item.get("is_table"))
                item["ft_score"] = float(item.get("ft_score") or 0.0)
                if not item.get("title"):
                    item["title"] = item.get("document_title") or item.get("file_name")
                results.append(item)
            return results
        except Exception as exc:
            logger.warning("mysql ngram search failed: %s", exc)
            return []

    def lookup_doc_meta(self, chunk_uids: list[str]) -> dict[str, dict[str, Any]]:
        """Batch-enrich chunk hits with owning document title, file name and source URL."""
        cleaned = [str(uid).strip() for uid in chunk_uids if str(uid).strip()]
        if not cleaned:
            return {}
        placeholders = ", ".join(["%s"] * len(cleaned))
        sql = (
            "SELECT c.chunk_uid, d.doc_uid, d.title, d.file_name, d.source_url "
            "FROM rag_chunks_meta c "
            "INNER JOIN rag_documents d ON d.doc_uid = c.doc_uid "
            f"WHERE c.chunk_uid IN ({placeholders})"
        )
        try:
            with self._connection_factory() as connection:
                with connection.cursor() as cursor:
                    cursor.execute(sql, tuple(cleaned))
                    rows = cursor.fetchall() or []
            meta: dict[str, dict[str, Any]] = {}
            for row in rows:
                if isinstance(row, dict):
                    uid = str(row.get("chunk_uid") or "")
                    doc_uid = row.get("doc_uid")
                    doc_title = row.get("title")
                    file_name = row.get("file_name")
                    source_url = row.get("source_url")
                else:
                    uid = str(row[0] or "")
                    doc_uid, doc_title, file_name, source_url = row[1], row[2], row[3], row[4]
                if uid:
                    meta[uid] = {
                        "doc_uid": doc_uid,
                        "document_title": doc_title,
                        "title": doc_title or file_name,
                        "file_name": file_name,
                        "source_url": source_url,
                    }
            return meta
        except Exception as exc:
            logger.warning("mysql doc meta lookup failed: %s", exc)
            return {}


def make_mysql_connection_factory(cfg: Any):
    """Build a pymysql connection factory for rag_documents / rag_chunks_meta."""
    import pymysql

    def _connect():
        return pymysql.connect(
            host=cfg.mysql_host,
            port=int(cfg.mysql_port),
            user=cfg.mysql_user,
            password=cfg.mysql_password,
            database=cfg.mysql_database,
            charset="utf8mb4",
            autocommit=True,
            connect_timeout=2,
            read_timeout=5,
            write_timeout=5,
        )

    return _connect


class Ingestor:
    """Parse a PDF and idempotently persist its chunks into metadata and the vector store."""

    def __init__(self, retriever: HybridRetriever, metadata_store: Any | None = None) -> None:
        self._retriever = retriever
        self._metadata_store = metadata_store or InMemoryMetadataStore()

    @property
    def metadata_store(self) -> Any:
        return self._metadata_store

    def ingest(self, content: bytes, *, market: str, secid: str, user_id: int | None,
               stock_name: str, title: str, source_type: str = "OTHER",
               fiscal_period: str | None = None, file_name: str | None = None,
               source_url: str | None = None, doc_uid: str | None = None,
               chunk_size: int = 500, overlap: int = 50,
               max_pages: int | None = None) -> IngestResult:
        validate_scope(market, secid)
        if not content:
            raise ValueError("PDF 内容为空")
        uid = doc_uid or hashlib.md5(content).hexdigest()
        if max_pages is not None:
            chunks, page_count = parse_pdf_bytes(
                content, uid, chunk_size, overlap, max_pages=max_pages
            )
        else:
            chunks, page_count = parse_pdf_bytes(content, uid, chunk_size, overlap)
        if not chunks:
            raise ValueError("PDF 解析失败或无可提取内容")

        normalized_source = source_type if source_type in _ALLOWED_SOURCE_TYPES else "OTHER"
        decorated = [
            _DecoratedChunk(chunk, market=market, secid=secid,
                            fiscal_period=fiscal_period, source_type=normalized_source,
                            doc_uid=uid, document_title=title, file_name=file_name,
                            source_url=source_url)
            for chunk in chunks
        ]

        self._metadata_store.upsert_document({
            "doc_uid": uid,
            "user_id": user_id,
            "market": market,
            "secid": secid,
            "stock_name": stock_name,
            "fiscal_period": fiscal_period,
            "source_type": normalized_source,
            "title": title,
            "source_url": source_url,
            "file_name": file_name,
            "file_hash": hashlib.sha256(content).hexdigest(),
            "page_count": page_count,
            "status": "PARSED",
            "ingested_at": datetime.now().isoformat(),
        })
        self._metadata_store.replace_chunks(uid, decorated)
        stored = self._retriever.upsert_chunks(
            decorated, market=market, secid=secid, user_id=user_id,
            source_type=normalized_source, fiscal_period=fiscal_period,
            doc_uid=uid, document_title=title, file_name=file_name, source_url=source_url,
        )
        logger.info("ingested doc=%s market=%s secid=%s chunks=%d", uid, market, secid, len(stored))
        return IngestResult(doc_uid=uid, page_count=page_count,
                            chunk_count=len(stored), chunk_uids=stored)


@dataclass
class _DecoratedChunk:
    """A ParsedChunk enriched with entity metadata before storage."""

    chunk: ParsedChunk
    market: str
    secid: str
    fiscal_period: str | None
    source_type: str
    doc_uid: str | None = None
    document_title: str | None = None
    file_name: str | None = None
    source_url: str | None = None

    @property
    def chunk_uid(self) -> str:
        return self.chunk.chunk_uid

    @property
    def content(self) -> str:
        return self.chunk.content

    @property
    def page_no(self) -> int:
        return self.chunk.page_no

    @property
    def section_path(self) -> str:
        return self.chunk.section_path

    @property
    def is_table(self) -> bool:
        return self.chunk.is_table

    @property
    def token_count(self) -> int:
        return self.chunk.token_count
