"""Table-aware PDF chunking: page numbers, section paths and Markdown tables are preserved."""
from __future__ import annotations

import io
import logging
import re
from dataclasses import dataclass
from typing import Any

import pdfplumber

logger = logging.getLogger("ai_engine.rag.table_chunker")

_SECTION_PATTERNS = (
    re.compile(r"^\s*(第[一二三四五六七八九十百零\d]+[节章])"),
    re.compile(r"^\s*(Chapter\s+\d+)", re.IGNORECASE),
    re.compile(r"^\s*([一二三四五六七八九十]+、)"),
    re.compile(r"^\s*(\d+(?:\.\d+)*\s+\S{2,})"),
)


@dataclass
class ParsedChunk:
    """A single retrievable chunk. ``is_table`` marks Markdown financial tables."""

    chunk_uid: str
    content: str
    page_no: int
    section_path: str
    is_table: bool
    token_count: int


def _approx_tokens(text: str) -> int:
    return max(1, len(text.strip()) // 2)


def detect_section(text: str, page_no: int) -> str:
    """Return the first heading-like line as the section path, else a page marker."""
    for line in (text or "").splitlines():
        stripped = line.strip()
        if not stripped:
            continue
        for pattern in _SECTION_PATTERNS:
            if pattern.match(stripped):
                return stripped[:120]
    return f"第{page_no}页"


def table_to_markdown(rows: list[list[Any]] | None) -> str:
    """Convert a pdfplumber table into a complete Markdown table (header + units preserved)."""
    cleaned = [
        ["" if cell is None else str(cell).replace("\n", " ").strip() for cell in row]
        for row in (rows or [])
        if row
    ]
    if not cleaned:
        return ""
    width = max(len(row) for row in cleaned)
    normalized = [row + [""] * (width - len(row)) for row in cleaned]
    header = normalized[0]
    lines = ["| " + " | ".join(header) + " |",
             "| " + " | ".join(["---"] * width) + " |"]
    for row in normalized[1:]:
        lines.append("| " + " | ".join(row) + " |")
    return "\n".join(lines)


def chunk_text(text: str, chunk_size: int = 500, overlap: int = 50) -> list[str]:
    """Paragraph-aware chunking with a small tail overlap."""
    normalized = re.sub(r"[ \t]+", " ", text or "").strip()
    if not normalized:
        return []
    paragraphs = [part.strip() for part in re.split(r"\n\s*\n", normalized) if part.strip()]
    if not paragraphs:
        paragraphs = [normalized]
    chunks: list[str] = []
    buffer = ""
    for paragraph in paragraphs:
        if not buffer:
            buffer = paragraph
        elif len(buffer) + 1 + len(paragraph) <= chunk_size:
            buffer += "\n" + paragraph
        else:
            chunks.append(buffer)
            tail = buffer[-overlap:] if overlap > 0 else ""
            buffer = (tail + "\n" + paragraph).strip() if tail else paragraph
    if buffer:
        chunks.append(buffer)
    return chunks


def parse_page(page: Any, doc_uid: str, chunk_size: int = 500, overlap: int = 50) -> list[ParsedChunk]:
    """Extract tables first (``is_table=1``) then body text for a single PDF page."""
    page_no = int(getattr(page, "page_number", 1) or 1)
    try:
        text = page.extract_text() or ""
    except Exception as exc:
        logger.warning("page %s extract_text failed: %s", page_no, exc)
        text = ""
    section = detect_section(text, page_no)
    chunks: list[ParsedChunk] = []

    try:
        tables = page.extract_tables() or []
    except Exception as exc:
        logger.warning("page %s extract_tables failed: %s", page_no, exc)
        tables = []
    for index, table in enumerate(tables):
        content = table_to_markdown(table)
        if not content.strip():
            continue
        chunks.append(ParsedChunk(
            chunk_uid=f"{doc_uid}-p{page_no}-t{index}",
            content=content,
            page_no=page_no,
            section_path=section,
            is_table=True,
            token_count=_approx_tokens(content),
        ))

    for index, piece in enumerate(chunk_text(text, chunk_size, overlap)):
        chunks.append(ParsedChunk(
            chunk_uid=f"{doc_uid}-p{page_no}-c{index}",
            content=piece,
            page_no=page_no,
            section_path=section,
            is_table=False,
            token_count=_approx_tokens(piece),
        ))
    return chunks


def parse_pdf_bytes(data: bytes, doc_uid: str, chunk_size: int = 500,
                    overlap: int = 50,
                    max_pages: int | None = None) -> tuple[list[ParsedChunk], int]:
    """Parse a PDF (optionally capped to the first ``max_pages`` pages).

    Returns ``(chunks, total_page_count)``; parse failures yield ``([], 0)``.
    """
    try:
        with pdfplumber.open(io.BytesIO(data)) as pdf:
            total_pages = len(pdf.pages)
            target_pages = (
                pdf.pages[:max_pages]
                if max_pages is not None and int(max_pages) > 0
                else pdf.pages
            )
            chunks: list[ParsedChunk] = []
            for page in target_pages:
                try:
                    chunks.extend(parse_page(page, doc_uid, chunk_size, overlap))
                except Exception as exc:
                    page_no = getattr(page, "page_number", "?")
                    logger.warning("page %s parse failed: %s", page_no, exc)
            return chunks, total_pages
    except Exception as exc:
        logger.warning("pdfplumber.open failed for doc=%s: %s", doc_uid, exc)
        return [], 0
