"""Embedding adapters for financial RAG: OpenAI-compatible API with deterministic hash fallback."""
from __future__ import annotations

import hashlib
import logging
import math
import re
from typing import Any

import httpx

logger = logging.getLogger("ai_engine.rag.embedder")

_TOKEN_PATTERN = re.compile(r"[A-Za-z0-9]+|[\u4e00-\u9fff]")
_CJK_RUN_PATTERN = re.compile(r"[\u4e00-\u9fff]{2,}")
DEFAULT_HASH_DIM = 64

_FINANCIAL_SYNONYMS: tuple[tuple[tuple[str, ...], tuple[str, ...]], ...] = (
    (("营业收入", "营收"), ("operating", "revenue")),
    (("归母净利润", "净利润", "净利"), ("net", "profit")),
    (("毛利率", "毛利"), ("gross", "margin")),
    (("分红", "股息", "派息"), ("dividend", "payout")),
    (("回购",), ("buyback", "repurchase")),
    (("自由现金流", "现金流"), ("cash", "flow", "free")),
    (("资本开支",), ("capex", "capital", "expenditure")),
    (("新业务价值",), ("nbv", "value")),
    (("代理人",), ("agent", "agents")),
    (("风险",), ("risk", "risks")),
    (("年度报告", "年报"), ("annual", "report")),
    (("中期报告", "中报"), ("interim", "report")),
)


def tokenize(text: str) -> list[str]:
    return _TOKEN_PATTERN.findall((text or "").lower())


def bm25_tokenize(text: str, *, expand_synonyms: bool = False) -> list[str]:
    """Tokenizer for sparse BM25: unigrams + CJK bigrams + optional bilingual financial synonyms."""
    lowered = (text or "").lower()
    tokens = _TOKEN_PATTERN.findall(lowered)
    for run in _CJK_RUN_PATTERN.findall(lowered):
        for idx in range(len(run) - 1):
            tokens.append(run[idx: idx + 2])
    if expand_synonyms:
        for zh_terms, en_terms in _FINANCIAL_SYNONYMS:
            zh_hit = any(term in lowered for term in zh_terms)
            en_hit = all(term in tokens for term in en_terms)
            if zh_hit:
                tokens.extend(en_terms)
            if en_hit:
                for term in zh_terms:
                    tokens.extend(_TOKEN_PATTERN.findall(term))
                    if len(term) >= 2:
                        tokens.extend(term[i: i + 2] for i in range(len(term) - 1))
    return tokens


def hash_embedding(text: str, dim: int = DEFAULT_HASH_DIM) -> list[float]:
    """Deterministic local embedding so retrieval works offline and in unit tests."""
    safe_dim = max(1, int(dim))
    vector = [0.0] * safe_dim
    for token in tokenize(text):
        index = int(hashlib.md5(token.encode("utf-8")).hexdigest(), 16) % safe_dim
        vector[index] += 1.0
    norm = math.sqrt(sum(value * value for value in vector)) or 1.0
    return [value / norm for value in vector]


def _l2_normalize(vector: list[float]) -> list[float]:
    floats = [float(v) for v in vector]
    norm = math.sqrt(sum(v * v for v in floats))
    if norm <= 0.0:
        return floats
    return [v / norm for v in floats]


class HashEmbedder:
    """Offline / test fallback embedder using normalized MD5 feature hashing."""

    backend = "hash_fallback"

    def __init__(self, dim: int = DEFAULT_HASH_DIM) -> None:
        self.dim = max(1, int(dim))
        self.model = f"hash-{self.dim}d"

    def embed_texts(self, texts: list[str]) -> list[list[float]]:
        return [hash_embedding(text, self.dim) for text in texts]

    def embed_query(self, text: str) -> list[float]:
        return hash_embedding(text, self.dim)

    def embed_texts_with_meta(self, texts: list[str]) -> tuple[list[list[float]], str]:
        return self.embed_texts(texts), self.backend

    def embed_query_with_meta(self, text: str) -> tuple[list[float], str]:
        return self.embed_query(text), self.backend


class OpenAICompatibleEmbedder:
    """Calls POST {api_base}/embeddings and degrades cleanly to HashEmbedder on fault."""

    def __init__(self, api_base: str, api_key: str, model: str,
                 dim: int | None = 1024, timeout_seconds: float = 15.0,
                 batch_size: int = 32, send_dimensions: bool = False,
                 transport: httpx.BaseTransport | None = None) -> None:
        self._api_base = (api_base or "").rstrip("/")
        self._api_key = api_key or ""
        self.model = (model or "").strip()
        self.dim = int(dim) if dim and int(dim) > 0 else DEFAULT_HASH_DIM
        self._timeout = max(1.0, float(timeout_seconds))
        self._batch_size = max(1, int(batch_size))
        self._send_dimensions = bool(send_dimensions)
        self._transport = transport
        self.last_degraded = False

    @property
    def backend(self) -> str:
        return "hash_fallback" if self.last_degraded else "openai_compatible"

    def embed_texts(self, texts: list[str]) -> list[list[float]]:
        vectors, _ = self.embed_texts_with_meta(texts)
        return vectors

    def embed_query(self, text: str) -> list[float]:
        vector, _ = self.embed_query_with_meta(text)
        return vector

    def embed_query_with_meta(self, text: str) -> tuple[list[float], str]:
        vectors, used_backend = self.embed_texts_with_meta([text])
        return vectors[0], used_backend

    def embed_texts_with_meta(self, texts: list[str]) -> tuple[list[list[float]], str]:
        if not texts:
            self.last_degraded = False
            return [], "openai_compatible"
        if not self._api_base or not self._api_key or not self.model:
            self.last_degraded = True
            return [hash_embedding(text, self.dim) for text in texts], "hash_fallback"

        all_vectors: list[list[float]] = []
        try:
            url = f"{self._api_base}/embeddings"
            headers = {
                "Authorization": f"Bearer {self._api_key}",
                "Content-Type": "application/json",
            }
            with httpx.Client(timeout=self._timeout, transport=self._transport) as client:
                for offset in range(0, len(texts), self._batch_size):
                    batch = [str(item or "") or " " for item in texts[offset:offset + self._batch_size]]
                    payload: dict[str, Any] = {"model": self.model, "input": batch}
                    if self._send_dimensions and self.dim:
                        payload["dimensions"] = self.dim
                    response = client.post(url, json=payload, headers=headers)
                    if response.status_code >= 400:
                        raise RuntimeError(f"embedding status {response.status_code}: {response.text[:180]}")
                    body = response.json()
                    rows = sorted(body.get("data") or [], key=lambda item: int(item.get("index", 0)))
                    if len(rows) != len(batch):
                        raise RuntimeError(f"embedding count mismatch: expected {len(batch)}, got {len(rows)}")
                    for row in rows:
                        vec = _l2_normalize(row.get("embedding") or [])
                        if not vec:
                            raise RuntimeError("empty embedding vector returned")
                        if len(vec) != self.dim:
                            self.dim = len(vec)
                        all_vectors.append(vec)
            self.last_degraded = False
            return all_vectors, "openai_compatible"
        except Exception as exc:
            logger.warning("embedding API failed, falling back to hash_embedding: %s", exc)
            self.last_degraded = True
            return [hash_embedding(text, self.dim) for text in texts], "hash_fallback"


def build_embedder(cfg: Any) -> HashEmbedder | OpenAICompatibleEmbedder:
    model = str(getattr(cfg, "embedding_model", "") or "").strip()
    dim = int(getattr(cfg, "embedding_dim", DEFAULT_HASH_DIM) or DEFAULT_HASH_DIM)
    if not model:
        return HashEmbedder(dim=dim)
    return OpenAICompatibleEmbedder(
        api_base=str(getattr(cfg, "embedding_api_base", "") or ""),
        api_key=str(getattr(cfg, "embedding_api_key", "") or ""),
        model=model,
        dim=dim,
        send_dimensions=bool(getattr(cfg, "embedding_send_dimensions", False)),
    )
