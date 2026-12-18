"""Table-aware chunking keeps page numbers, section paths and Markdown tables."""
from rag.table_chunker import (
    ParsedChunk,
    chunk_text,
    detect_section,
    parse_page,
    parse_pdf_bytes,
    table_to_markdown,
)


class FakePage:
    def __init__(self, page_number: int, text: str, tables: list[list[list[str]]] | None = None):
        self.page_number = page_number
        self._text = text
        self._tables = tables or []

    def extract_text(self) -> str:
        return self._text

    def extract_tables(self) -> list[list[list[str]]]:
        return self._tables


def test_table_is_converted_to_complete_markdown():
    rows = [["项目", "2024年", "单位"], ["营业收入", "1000", "万元"], [None, "ignored", "x"]]
    markdown = table_to_markdown(rows)

    assert "| 项目 | 2024年 | 单位 |" in markdown
    assert "| --- | --- | --- |" in markdown
    assert "| 营业收入 | 1000 | 万元 |" in markdown


def test_parse_page_emits_table_chunk_with_is_table_flag():
    page = FakePage(
        page_number=3,
        text="第三节 管理层讨论与分析\n公司营业收入同比增长。\n\n毛利率保持稳定。",
        tables=[[["项目", "金额"], ["营业收入", "1000"]]],
    )

    chunks = parse_page(page, "doc123")

    tables = [chunk for chunk in chunks if chunk.is_table]
    assert len(tables) == 1
    assert tables[0].chunk_uid == "doc123-p3-t0"
    assert tables[0].page_no == 3
    assert "| 项目 | 金额 |" in tables[0].content
    assert tables[0].section_path == "第三节 管理层讨论与分析"

    body = [chunk for chunk in chunks if not chunk.is_table]
    assert body, "正文切片必须存在"
    assert all(chunk.page_no == 3 for chunk in body)


def test_detect_section_falls_back_to_page_marker():
    assert detect_section("无标题正文", 7) == "第7页"
    assert detect_section("Chapter 2 Results", 1) == "Chapter 2 Results"


def test_chunk_text_respects_size_and_keeps_overlap():
    text = "第一段内容。" * 40 + "\n\n" + "第二段内容。" * 40
    pieces = chunk_text(text, chunk_size=120, overlap=20)

    assert len(pieces) >= 2
    # the second piece starts with the tail of the previous chunk (overlap preserved)
    assert pieces[1].startswith(pieces[0][-20:])


def test_parse_pdf_bytes_returns_empty_on_invalid_pdf():
    chunks, page_count = parse_pdf_bytes(b"not-a-real-pdf", "bad")

    assert chunks == []
    assert page_count == 0


def test_parsed_chunk_is_dataclass_with_token_count():
    chunk = ParsedChunk("uid", "content", 1, "第1页", False, 4)

    assert chunk.chunk_uid == "uid"
    assert chunk.token_count == 4
