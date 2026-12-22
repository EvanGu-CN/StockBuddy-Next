"""Hybrid dense + BM25/MySQL-ngram retrieval with RRF fusion and strict (market, secid) isolation."""
from __future__ import annotations

import logging
import math
import re
import uuid
from collections import Counter
from datetime import datetime
from typing import Any

from rag.embedder import HashEmbedder, bm25_tokenize, hash_embedding, tokenize
from rag.freshness import conflict_metrics_by_chunk, detect_conflicts
from rag.qdrant_schema import COLLECTION, EMBEDDING_DIM
from rag.rerank import rerank_candidates

logger = logging.getLogger("ai_engine.rag.hybrid_retriever")

_A_SHARE_SECID = re.compile(r"^[012]\.\d{6}$")
_HK_SECID = re.compile(r"^116\.\d{5}$")
_RRF_K = 60
_QDRANT_UPSERT_BATCH = 64


def cosine(left: list[float], right: list[float]) -> float:
    return sum(a * b for a, b in zip(left, right))


def validate_scope(market: str, secid: str) -> None:
    """Reject anything that is not a valid A-share or HK entity."""
    if market == "A_SHARE" and secid and _A_SHARE_SECID.match(secid):
        return
    if market == "HK_STOCK" and secid and _HK_SECID.match(secid):
        return
    raise ValueError("非法 market/secid 组合，A/H 实体必须绑定合法的 market 与 secid")


def bm25_scores(query: str, documents: list[dict[str, Any]], k1: float = 1.5,
                b: float = 0.75) -> list[float]:
    if not documents:
        return []
    tokenized = [bm25_tokenize(document.get("content", ""), expand_synonyms=False)
                 for document in documents]
    average_length = sum(len(tokens) for tokens in tokenized) / len(tokenized) or 1.0
    document_frequency: Counter[str] = Counter()
    for tokens in tokenized:
        document_frequency.update(set(tokens))
    total = len(documents)
    query_terms = bm25_tokenize(query, expand_synonyms=True)
    scores: list[float] = []
    for tokens in tokenized:
        term_frequency = Counter(tokens)
        length = len(tokens)
        score = 0.0
        for term in query_terms:
            if term_frequency[term] == 0:
                continue
            idf = math.log(1 + (total - document_frequency[term] + 0.5) / (document_frequency[term] + 0.5))
            score += idf * (term_frequency[term] * (k1 + 1)) / (
                    term_frequency[term] + k1 * (1 - b + b * length / average_length))
        scores.append(score)
    return scores


def _point_id(chunk_uid: str) -> str:
    """Qdrant point ids must be UUID/int; keep chunk_uid stable inside the payload."""
    return str(uuid.uuid5(uuid.NAMESPACE_URL, chunk_uid))


def _scope_filter(market: str, secid: str) -> Any:
    try:
        from qdrant_client import models
    except Exception:
        return None
    return models.Filter(must=[
        models.FieldCondition(key="market", match=models.MatchValue(value=market)),
        models.FieldCondition(key="secid", match=models.MatchValue(value=secid)),
    ])


def _field(chunk: Any, name: str, default: Any = None) -> Any:
    if isinstance(chunk, dict):
        return chunk.get(name, default)
    return getattr(chunk, name, default)


class HybridRetriever:
    """Qdrant dense + MySQL ngram / BM25 sparse retrieval, fused with RRF (k=60).

    ``market`` and ``secid`` are validated and applied as a hard scope filter so the
    same underlying company never leaks A-share chunks into an HK search (or vice versa).
    """

    def __init__(self, qdrant_client: Any | None = None, collection: str = COLLECTION,
                 embedding_dim: int = EMBEDDING_DIM, candidate_limit: int = 20,
                 embedder: Any | None = None, sparse_store: Any | None = None) -> None:
        self._qdrant = qdrant_client
        self._embedder = embedder or HashEmbedder(dim=embedding_dim)
        self._dim = int(getattr(self._embedder, "dim", embedding_dim) or embedding_dim)
        self._collection = collection
        self._candidate_limit = candidate_limit
        self._sparse_store = sparse_store
        self._memory: list[dict[str, Any]] = []

    def upsert_chunks(self, chunks: list[Any], *, market: str, secid: str, user_id: int | None,
                      source_type: str | None = None, fiscal_period: str | None = None,
                      doc_uid: str | None = None, document_title: str | None = None,
                      file_name: str | None = None, source_url: str | None = None) -> list[str]:
        validate_scope(market, secid)
        valid_chunks: list[tuple[Any, str, str]] = []
        for chunk in chunks:
            content = _field(chunk, "content") or ""
            chunk_uid = _field(chunk, "chunk_uid")
            if content and chunk_uid:
                valid_chunks.append((chunk, content, chunk_uid))
        if not valid_chunks:
            return []

        vectors = self._embed_texts([content for _, content, _ in valid_chunks])
        stored: list[str] = []
        qdrant_points: list[dict[str, Any]] = []
        for (chunk, content, chunk_uid), vector in zip(valid_chunks, vectors):
            resolved_doc_uid = doc_uid or _field(chunk, "doc_uid")
            resolved_title = document_title or _field(chunk, "document_title") or _field(chunk, "title")
            resolved_file = file_name or _field(chunk, "file_name")
            resolved_url = source_url or _field(chunk, "source_url")
            point = {
                "chunk_uid": chunk_uid,
                "content": content,
                "market": market,
                "secid": secid,
                "user_id": user_id,
                "source_type": source_type,
                "fiscal_period": fiscal_period,
                "is_table": bool(_field(chunk, "is_table", False)),
                "page_no": _field(chunk, "page_no"),
                "section_path": _field(chunk, "section_path"),
                "doc_uid": resolved_doc_uid,
                "document_title": resolved_title,
                "title": resolved_title or resolved_file,
                "file_name": resolved_file,
                "source_url": resolved_url,
                "vector": vector,
            }
            self._memory.append(point)
            stored.append(chunk_uid)
            if self._qdrant is not None:
                qdrant_points.append({
                    "id": _point_id(chunk_uid),
                    "vector": point["vector"],
                    "payload": {key: value for key, value in point.items() if key != "vector"},
                })
        if self._qdrant is not None and qdrant_points:
            for offset in range(0, len(qdrant_points), _QDRANT_UPSERT_BATCH):
                batch = qdrant_points[offset:offset + _QDRANT_UPSERT_BATCH]
                try:
                    self._qdrant.upsert(collection_name=self._collection, points=batch)
                except Exception as exc:
                    logger.warning("qdrant batch upsert failed (offset=%d, size=%d): %s",
                                   offset, len(batch), exc)
        return stored

    def _candidates(self, market: str, secid: str, user_id: int | None) -> list[dict[str, Any]]:
        deduped: dict[str, dict[str, Any]] = {}
        for point in self._memory:
            if point["market"] != market or point["secid"] != secid:
                continue
            if user_id is not None and point.get("user_id") not in (None, user_id):
                continue
            deduped[point["chunk_uid"]] = point
        return list(deduped.values())

    def _qdrant_hits(self, query_vector: list[float], market: str, secid: str) -> list[dict[str, Any]]:
        """Optional Qdrant dense recall guarded by a hard payload filter."""
        if self._qdrant is None:
            return []
        query_filter = _scope_filter(market, secid)
        try:
            # qdrant-client >= 1.10 用 query_points 取代 search；只调 search 会抛
            # AttributeError 并被静默吞掉，导致稠密召回长期失效。
            if hasattr(self._qdrant, "query_points"):
                response = self._qdrant.query_points(
                    collection_name=self._collection,
                    query=query_vector,
                    query_filter=query_filter,
                    limit=self._candidate_limit,
                    with_payload=True,
                )
                hits = getattr(response, "points", response)
            else:
                hits = self._qdrant.search(
                    collection_name=self._collection,
                    query_vector=query_vector,
                    query_filter=query_filter,
                    limit=self._candidate_limit,
                    with_payload=True,
                )
        except Exception:
            return []
        documents: list[dict[str, Any]] = []
        for hit in hits or []:
            payload = getattr(hit, "payload", None) or {}
            if payload.get("market") != market or payload.get("secid") != secid:
                continue
            documents.append(payload)
        return documents

    def search(self, query: str, market: str, secid: str, top_k: int = 8,
               user_id: int | None = None, now: datetime | None = None) -> list[dict[str, Any]]:
        """Backward-compatible entry: returns the ranked items only."""
        return self.search_with_meta(query, market, secid, top_k=top_k,
                                     user_id=user_id, now=now)["items"]

    def search_with_meta(self, query: str, market: str, secid: str, top_k: int = 8,
                         user_id: int | None = None,
                         now: datetime | None = None) -> dict[str, Any]:
        """dense + sparse (MySQL ngram / BM25) -> RRF -> rule rerank -> freshness/conflict (O-05)."""
        validate_scope(market, secid)
        top_k = max(1, int(top_k))
        documents = [dict(doc) for doc in self._candidates(market, secid, user_id)]
        query_vector, embedding_backend = self._embed_query(query)
        embedding_dim = len(query_vector) or self._dim

        known_uids = {document["chunk_uid"] for document in documents}
        for remote in self._qdrant_hits(query_vector, market, secid):
            uid = remote.get("chunk_uid")
            if uid and uid not in known_uids:
                if user_id is None or remote.get("user_id") in (None, user_id):
                    documents.append(dict(remote))
                    known_uids.add(uid)

        limit = max(self._candidate_limit, top_k * 2)
        ft_scores_by_uid: dict[str, float] = {}
        for sparse_doc in self._sparse_hits(query, market, secid, user_id, limit):
            uid = sparse_doc.get("chunk_uid")
            if not uid:
                continue
            if user_id is not None and sparse_doc.get("user_id") not in (None, user_id):
                continue
            ft_scores_by_uid[uid] = max(ft_scores_by_uid.get(uid, 0.0),
                                        float(sparse_doc.get("ft_score") or 0.0))
            if uid not in known_uids:
                documents.append(dict(sparse_doc))
                known_uids.add(uid)

        # 进程内缓存为空不代表没有数据：Qdrant 或 MySQL FULLTEXT 里可能已有重启前入库的切片
        if not documents:
            return {"items": [], "retrieval": self._empty_retrieval(
                query, embedding_backend=embedding_backend, embedding_dim=embedding_dim)}

        missing_vec_indices = [
            idx for idx, doc in enumerate(documents)
            if not isinstance(doc.get("vector"), list) or len(doc["vector"]) != embedding_dim
        ]
        if missing_vec_indices:
            missing_vectors = self._embed_texts(
                [str(documents[idx].get("content") or "") for idx in missing_vec_indices]
            )
            for idx, vec in zip(missing_vec_indices, missing_vectors):
                documents[idx]["vector"] = vec

        dense_order = sorted(range(len(documents)),
                             key=lambda index: cosine(query_vector, documents[index]["vector"]),
                             reverse=True)[:limit]

        if ft_scores_by_uid:
            sparse_backend = "mysql_ngram"
            sparse_order = sorted(
                (index for index, doc in enumerate(documents)
                 if ft_scores_by_uid.get(doc["chunk_uid"], 0.0) > 0),
                key=lambda index: (-ft_scores_by_uid[documents[index]["chunk_uid"]], index),
            )[:limit]
        else:
            sparse_backend = "memory_bm25"
            sparse_scores = bm25_scores(query, documents)
            sparse_order = sorted(range(len(documents)),
                                  key=lambda index: (-sparse_scores[index], index))[:limit]
            sparse_order = [index for index in sparse_order if sparse_scores[index] > 0]

        dense_rank = {index: rank for rank, index in enumerate(dense_order)}
        sparse_rank = {index: rank for rank, index in enumerate(sparse_order)}

        fused: dict[int, float] = {}
        for rank, index in enumerate(dense_order):
            fused[index] = fused.get(index, 0.0) + 1.0 / (_RRF_K + rank + 1)
        for rank, index in enumerate(sparse_order):
            fused[index] = fused.get(index, 0.0) + 1.0 / (_RRF_K + rank + 1)

        # 重排只作用于融合池前 top_k*3 条，成本有界；命中外的切片不会因特征被拉回
        pool = sorted(fused.items(), key=lambda pair: (-pair[1], documents[pair[0]]["chunk_uid"]))
        pool = pool[:max(top_k * 3, top_k)]
        candidates = [{
            "document": documents[index],
            "rrf": score,
            "rank": rank,
            "channels": [name for name, ranking in (("dense", dense_rank), ("sparse", sparse_rank))
                         if index in ranking],
        } for rank, (index, score) in enumerate(pool)]

        reranked = rerank_candidates(query, candidates, now=now)[:top_k]
        missing_meta_uids = [
            entry["document"]["chunk_uid"]
            for entry in reranked
            if not (entry["document"].get("document_title") or entry["document"].get("title")
                    or entry["document"].get("file_name"))
        ]
        enriched_meta: dict[str, dict[str, Any]] = {}
        lookup_fn = getattr(self._sparse_store, "lookup_doc_meta", None)
        if missing_meta_uids and callable(lookup_fn):
            enriched_meta = lookup_fn(missing_meta_uids) or {}

        selected = []
        for entry in reranked:
            doc = entry["document"]
            uid = doc["chunk_uid"]
            extra = enriched_meta.get(uid) or {}
            doc_title = doc.get("document_title") or extra.get("document_title") or doc.get("title") or extra.get("title")
            file_name = doc.get("file_name") or extra.get("file_name")
            selected.append({
                "chunk_uid": uid,
                "content": doc["content"],
                "score": round(entry["rrf"], 6),
                "rerank_score": entry["rerank_score"],
                "rerank_reasons": entry["rerank_reasons"],
                "channels": entry["channels"],
                "source_type": doc.get("source_type"),
                "fiscal_period": doc.get("fiscal_period"),
                "as_of": entry["as_of"],
                "freshness": entry["freshness"],
                "age_days": entry["age_days"],
                "page_no": doc.get("page_no"),
                "section_path": doc.get("section_path"),
                "is_table": doc.get("is_table"),
                "market": doc["market"],
                "secid": doc["secid"],
                "doc_uid": doc.get("doc_uid") or extra.get("doc_uid"),
                "document_title": doc_title,
                "title": doc_title or file_name,
                "file_name": file_name,
                "source_url": doc.get("source_url") or extra.get("source_url"),
            })

        conflicts = detect_conflicts(selected)
        conflict_map = conflict_metrics_by_chunk(conflicts)
        for item in selected:
            item["conflict_metrics"] = conflict_map.get(item["chunk_uid"], [])

        freshness_counts = {"FRESH": 0, "RECENT": 0, "STALE": 0, "UNKNOWN": 0}
        for item in selected:
            freshness_counts[item["freshness"]] = freshness_counts.get(item["freshness"], 0) + 1
        scores = [item["rerank_score"] for item in selected]
        retrieval = {
            "query": query,
            "poolSize": len(pool),
            "channels": {
                "dense": len(dense_order),
                "sparse": len(sparse_order),
                "fused": len(pool),
                "reranked": len(selected),
            },
            "freshness": freshness_counts,
            "conflicts": conflicts,
            "topRerankScore": max(scores) if scores else None,
            "avgRerankScore": round(sum(scores) / len(scores), 4) if scores else None,
            "embeddingBackend": embedding_backend,
            "embeddingModel": getattr(self._embedder, "model", "hash"),
            "embeddingDim": embedding_dim,
            "sparseBackend": sparse_backend,
        }
        return {"items": selected, "retrieval": retrieval}

    def _embed_texts(self, texts: list[str]) -> list[list[float]]:
        if hasattr(self._embedder, "embed_texts"):
            return self._embedder.embed_texts(texts)
        return [hash_embedding(text, self._dim) for text in texts]

    def _embed_query(self, query: str) -> tuple[list[float], str]:
        if hasattr(self._embedder, "embed_query_with_meta"):
            return self._embedder.embed_query_with_meta(query)
        if hasattr(self._embedder, "embed_query"):
            return self._embedder.embed_query(query), getattr(self._embedder, "backend", "custom")
        return hash_embedding(query, self._dim), "hash_fallback"

    def _sparse_hits(self, query: str, market: str, secid: str,
                     user_id: int | None, limit: int) -> list[dict[str, Any]]:
        if self._sparse_store is None or not hasattr(self._sparse_store, "search_ngram"):
            return []
        try:
            hits = self._sparse_store.search_ngram(
                query, market=market, secid=secid, user_id=user_id, limit=limit
            )
        except Exception as exc:
            logger.warning("sparse_store ngram query failed: %s", exc)
            return []
        return [
            hit for hit in (hits or [])
            if isinstance(hit, dict) and hit.get("market") == market and hit.get("secid") == secid
        ]

    def _empty_retrieval(self, query: str, *, embedding_backend: str | None = None,
                         embedding_dim: int | None = None) -> dict[str, Any]:
        return {
            "query": query,
            "poolSize": 0,
            "channels": {"dense": 0, "sparse": 0, "fused": 0, "reranked": 0},
            "freshness": {"FRESH": 0, "RECENT": 0, "STALE": 0, "UNKNOWN": 0},
            "conflicts": [],
            "topRerankScore": None,
            "avgRerankScore": None,
            "embeddingBackend": embedding_backend or getattr(self._embedder, "backend", "hash_fallback"),
            "embeddingModel": getattr(self._embedder, "model", "hash"),
            "embeddingDim": embedding_dim or self._dim,
            "sparseBackend": "mysql_ngram" if self._sparse_store is not None else "memory_bm25",
        }
