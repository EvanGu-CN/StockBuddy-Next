"""Hybrid retrieval must never leak the same company's A-share and HK chunks."""
import base64
import json

import httpx

from rag.embedder import OpenAICompatibleEmbedder
from rag.hybrid_retriever import HybridRetriever, hash_embedding
from rag.ingestor import InMemoryMetadataStore, Ingestor
from rag.qdrant_schema import COLLECTION, resolve_collection
from rag.table_chunker import ParsedChunk, parse_page


def _chunk(uid: str, content: str, page: int = 1, is_table: bool = False) -> ParsedChunk:
    return ParsedChunk(uid, content, page, f"第{page}页", is_table, max(1, len(content) // 2))


def test_search_isolates_a_share_from_hk_for_same_company():
    retriever = HybridRetriever()
    retriever.upsert_chunks(
        [_chunk("a-1", "贵州茅台 2024 年营业收入 1000 亿元，毛利率 91%。")],
        market="A_SHARE", secid="1.600519", user_id=None,
    )
    retriever.upsert_chunks(
        [_chunk("hk-1", "贵州茅台 港股公告 营业收入 1000 亿港元，毛利率 91%。")],
        market="HK_STOCK", secid="116.00700", user_id=None,
    )

    a_hits = retriever.search("营业收入 毛利率", "A_SHARE", "1.600519")
    hk_hits = retriever.search("营业收入 毛利率", "HK_STOCK", "116.00700")

    assert a_hits and hk_hits
    assert all(hit["market"] == "A_SHARE" for hit in a_hits)
    assert all(hit["market"] == "HK_STOCK" for hit in hk_hits)
    assert {hit["chunk_uid"] for hit in a_hits}.isdisjoint({"hk-1"})
    assert {hit["chunk_uid"] for hit in hk_hits}.isdisjoint({"a-1"})


def test_search_rejects_invalid_market_secid_pair():
    retriever = HybridRetriever()
    try:
        retriever.search("营收", "A_SHARE", "116.00700")
    except ValueError as exc:
        assert "market" in str(exc)
    else:  # pragma: no cover - must raise
        raise AssertionError("非法 market/secid 组合必须被拒绝")


def test_private_chunks_are_scoped_by_user():
    retriever = HybridRetriever()
    retriever.upsert_chunks([_chunk("shared", "平台共享年报 营业收入")],
                            market="A_SHARE", secid="1.600519", user_id=None)
    retriever.upsert_chunks([_chunk("u2", "用户二私有研报 营业收入")],
                            market="A_SHARE", secid="1.600519", user_id=2)

    hits = retriever.search("营业收入", "A_SHARE", "1.600519", user_id=1)

    assert {hit["chunk_uid"] for hit in hits} == {"shared"}


def test_recall_survives_a_process_restart_via_qdrant():
    """进程内缓存为空时，必须仍能从 Qdrant 召回重启前入库的切片。"""

    payload = {
        "chunk_uid": "persisted-1",
        "content": "营业收入 1000 亿元，净利润同比增长 8%",
        "market": "A_SHARE",
        "secid": "1.600519",
        "user_id": None,
        "page_no": 3,
        "section_path": "经营情况",
        "is_table": False,
    }

    class _Point:
        def __init__(self):
            self.payload = payload

    class _Response:
        def __init__(self):
            self.points = [_Point()]

    class _StubQdrant:
        """新客户端只有 query_points（qdrant-client >= 1.10 移除了 search）。"""

        def query_points(self, **_kwargs):
            return _Response()

    retriever = HybridRetriever(qdrant_client=_StubQdrant())

    hits = retriever.search("营业收入 净利润", "A_SHARE", "1.600519")

    assert [hit["chunk_uid"] for hit in hits] == ["persisted-1"]
    assert hits[0]["page_no"] == 3


def test_dense_recall_falls_back_to_legacy_search():
    payload = {"chunk_uid": "legacy-1", "content": "营业收入 1000 亿元",
               "market": "A_SHARE", "secid": "1.600519", "page_no": 1}

    class _Hit:
        def __init__(self):
            self.payload = payload

    class _LegacyQdrant:
        def search(self, **_kwargs):
            return [_Hit()]

    retriever = HybridRetriever(qdrant_client=_LegacyQdrant())

    hits = retriever.search("营业收入", "A_SHARE", "1.600519")

    assert [hit["chunk_uid"] for hit in hits] == ["legacy-1"]


def test_duplicate_chunk_uid_is_deduplicated():
    retriever = HybridRetriever()
    chunk = _chunk("dup-1", "重复切片 营业收入 1000")
    retriever.upsert_chunks([chunk], market="A_SHARE", secid="1.600519", user_id=None)
    retriever.upsert_chunks([chunk], market="A_SHARE", secid="1.600519", user_id=None)

    hits = retriever.search("营业收入", "A_SHARE", "1.600519", top_k=8)

    assert [hit["chunk_uid"] for hit in hits].count("dup-1") == 1


def test_ingestor_is_idempotent_and_parse_failures_are_rejected(monkeypatch):
    import rag.ingestor as ingestor_module

    def fake_parse(data, doc_uid, chunk_size=500, overlap=50):
        text = data.decode("utf-8")
        return [_chunk(f"{doc_uid}-p1-c0", text)], 1

    monkeypatch.setattr(ingestor_module, "parse_pdf_bytes", fake_parse)
    store = InMemoryMetadataStore()
    ingestor = Ingestor(HybridRetriever(), metadata_store=store)

    first = ingestor.ingest(b"A-share report body", market="A_SHARE", secid="1.600519",
                            user_id=1, stock_name="贵州茅台", title="2024 年报")
    second = ingestor.ingest(b"A-share report body", market="A_SHARE", secid="1.600519",
                             user_id=1, stock_name="贵州茅台", title="2024 年报")

    assert first.doc_uid == second.doc_uid
    assert len(store.documents) == 1
    assert len(store.chunks[first.doc_uid]) == 1

    try:
        ingestor.ingest(b"", market="A_SHARE", secid="1.600519", user_id=1,
                        stock_name="贵州茅台", title="空文件")
    except ValueError as exc:
        assert "为空" in str(exc)
    else:  # pragma: no cover - must raise
        raise AssertionError("空 PDF 必须被拒绝")


def test_rag_search_endpoint_requires_hmac(client):
    response = client.post("/internal/v1/rag/search",
                           json={"query": "营收", "market": "A_SHARE", "secid": "1.600519"})
    assert response.status_code == 401


def test_rag_api_ingest_then_search_stays_in_scope(client, signed, monkeypatch):
    import rag.ingestor as ingestor_module

    def fake_parse(data, doc_uid, chunk_size=500, overlap=50):
        text = data.decode("utf-8")
        return [_chunk(f"{doc_uid}-p1-c0", text, is_table=True)], 2

    monkeypatch.setattr(ingestor_module, "parse_pdf_bytes", fake_parse)

    def post(path: str, payload: dict):
        body = json.dumps(payload, ensure_ascii=False)
        headers = {**signed("POST", path, body), "Content-Type": "application/json"}
        return client.post(path, content=body, headers=headers)

    a_response = post("/internal/v1/rag/ingest", {
        "market": "A_SHARE", "secid": "1.600519", "stock_name": "贵州茅台",
        "title": "A 股年报", "source_type": "ANNUAL_REPORT", "user_id": 1,
        "content_base64": base64.b64encode("贵州茅台 A 股年报：营业收入 1000 亿元".encode()).decode(),
    })
    hk_response = post("/internal/v1/rag/ingest", {
        "market": "HK_STOCK", "secid": "116.00700", "stock_name": "腾讯控股",
        "title": "港股年报", "source_type": "ANNUAL_REPORT", "user_id": 1,
        "content_base64": base64.b64encode("腾讯控股 港股年报：营业收入 2000 亿港元".encode()).decode(),
    })

    assert a_response.status_code == 200, a_response.text
    assert hk_response.status_code == 200, hk_response.text
    assert a_response.json()["pageCount"] == 2
    assert a_response.json()["chunks"] == 1

    search = post("/internal/v1/rag/search", {
        "query": "营业收入", "market": "A_SHARE", "secid": "1.600519", "user_id": 1,
    })

    assert search.status_code == 200, search.text
    items = search.json()["items"]
    retrieval = search.json()["retrieval"]
    assert items
    assert all(item["market"] == "A_SHARE" and item["secid"] == "1.600519" for item in items)
    assert all("港股" not in item["content"] for item in items)
    assert retrieval["channels"]["reranked"] == len(items)
    assert sum(retrieval["freshness"].values()) == len(items)


def test_hash_embedding_is_normalized():
    vector = hash_embedding("营业收入 1000 亿元")
    assert abs(sum(value * value for value in vector) - 1.0) < 1e-6


def test_upsert_chunks_batches_qdrant_calls():
    batch_sizes: list[int] = []

    class _StubQdrant:
        def upsert(self, *, collection_name, points):
            assert collection_name
            batch_sizes.append(len(points))

    retriever = HybridRetriever(qdrant_client=_StubQdrant())
    chunks = [_chunk(f"batch-{i}", f"营业收入 第 {i} 段") for i in range(130)]

    stored = retriever.upsert_chunks(chunks, market="A_SHARE", secid="1.600519", user_id=1)

    assert len(stored) == 130
    assert batch_sizes == [64, 64, 2]


def test_parse_page_retains_text_when_table_extraction_fails():
    class _BrokenTablePage:
        page_number = 5

        def extract_text(self):
            return "第一节 经营情况\n营业收入同比增长 15%。"

        def extract_tables(self):
            raise RuntimeError("broken pdf table structure")

    chunks = parse_page(_BrokenTablePage(), "doc-broken-table")

    assert chunks
    assert all(not c.is_table for c in chunks)
    assert any("营业收入同比增长 15%" in c.content for c in chunks)


def test_openai_compatible_embedder_enables_semantic_match_without_shared_tokens():
    """证明真实 Embedding 链路可让零共同词的语义同义句在 dense 通道胜出。"""
    seen_batches: list[list[str]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        payload = json.loads(request.content.decode("utf-8"))
        assert request.url.path.endswith("/embeddings")
        assert payload["model"] == "bge-m3"
        inputs = payload["input"]
        seen_batches.append(inputs)
        data = []
        for idx, text in enumerate(inputs):
            if "盈利能力" in text or "净利润" in text or "ROE" in text:
                vec = [0.98, 0.14, 0.0, 0.0]
            else:
                vec = [0.0, 0.0, 0.99, 0.10]
            data.append({"index": idx, "embedding": vec})
        return httpx.Response(200, json={"data": data})

    embedder = OpenAICompatibleEmbedder(
        api_base="https://embed.example.com/v1",
        api_key="test-key",
        model="bge-m3",
        dim=4,
        batch_size=2,
        transport=httpx.MockTransport(handler),
    )
    retriever = HybridRetriever(embedder=embedder, embedding_dim=4)
    retriever.upsert_chunks([
        _chunk("sem-1", "公司年度净利润同比增长 18%，ROE 提升至 21%。"),
        _chunk("sem-2", "公司召开股东大会审议章程修订议案。"),
        _chunk("sem-3", "董事会聘任证券事务代表公告。"),
    ], market="A_SHARE", secid="1.600519", user_id=None)

    # 查询词「盈利能力」与目标文本零字面重叠，仅靠真实 Embedding 语义召回排第一
    result = retriever.search_with_meta("盈利能力", "A_SHARE", "1.600519", top_k=3)

    assert len(seen_batches) == 3  # 2 + 1 upsert batches, plus 1 query
    assert result["items"][0]["chunk_uid"] == "sem-1"
    assert result["retrieval"]["embeddingBackend"] == "openai_compatible"
    assert result["retrieval"]["embeddingModel"] == "bge-m3"
    assert result["retrieval"]["embeddingDim"] == 4


def test_openai_compatible_embedder_falls_back_to_hash_on_error():
    def failing_handler(_request: httpx.Request) -> httpx.Response:
        return httpx.Response(503, json={"error": "service unavailable"})

    embedder = OpenAICompatibleEmbedder(
        api_base="https://embed.example.com/v1",
        api_key="test-key",
        model="bge-m3",
        dim=32,
        transport=httpx.MockTransport(failing_handler),
    )
    retriever = HybridRetriever(embedder=embedder, embedding_dim=32)
    retriever.upsert_chunks([_chunk("fb-1", "营业收入 1000 亿元")],
                            market="A_SHARE", secid="1.600519", user_id=None)

    result = retriever.search_with_meta("营业收入", "A_SHARE", "1.600519")

    assert result["items"][0]["chunk_uid"] == "fb-1"
    assert result["retrieval"]["embeddingBackend"] == "hash_fallback"
    assert result["retrieval"]["embeddingDim"] == 32


def test_sparse_store_mysql_ngram_recall_survives_empty_memory():
    class _StubSparseStore:
        def search_ngram(self, query: str, *, market: str, secid: str,
                         user_id: int | None = None, limit: int = 20):
            assert query == "现金流 分红"
            assert market == "A_SHARE"
            assert secid == "1.600519"
            return [
                {
                    "chunk_uid": "ng-public",
                    "content": "2025 年年度报告：经营现金流 520 亿元，分红率 55%。",
                    "market": "A_SHARE",
                    "secid": "1.600519",
                    "user_id": None,
                    "source_type": "ANNUAL_REPORT",
                    "fiscal_period": "2025A",
                    "is_table": False,
                    "page_no": 12,
                    "section_path": "财务摘要",
                    "ft_score": 4.82,
                },
                {
                    "chunk_uid": "ng-other-user",
                    "content": "用户二私有笔记：现金流 分红",
                    "market": "A_SHARE",
                    "secid": "1.600519",
                    "user_id": 999,
                    "source_type": "OTHER",
                    "ft_score": 9.9,
                },
            ]

    retriever = HybridRetriever(sparse_store=_StubSparseStore())
    result = retriever.search_with_meta("现金流 分红", "A_SHARE", "1.600519", user_id=1)

    assert [item["chunk_uid"] for item in result["items"]] == ["ng-public"]
    assert "sparse" in result["items"][0]["channels"]
    assert result["retrieval"]["sparseBackend"] == "mysql_ngram"
    assert resolve_collection(64) == COLLECTION
    assert resolve_collection(1024) == f"{COLLECTION}_1024"
