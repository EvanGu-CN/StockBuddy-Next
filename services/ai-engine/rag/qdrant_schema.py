"""Idempotent Qdrant collection and payload-index provisioning for financial RAG."""
from __future__ import annotations

import logging
from typing import Any

logger = logging.getLogger("ai_engine.rag.qdrant")

COLLECTION = "stockbuddy_v2_docs"
EMBEDDING_DIM = 64
PAYLOAD_INDEXES = ("market", "secid", "fiscal_period", "source_type")


def resolve_collection(dim: int, override: str = "") -> str:
    """Keep 64d default collection intact while isolating higher-dim embedding collections."""
    cleaned = (override or "").strip()
    if cleaned:
        return cleaned
    return COLLECTION if int(dim) == EMBEDDING_DIM else f"{COLLECTION}_{int(dim)}"


def ensure_collection(client: Any | None, collection: str = COLLECTION,
                      dim: int = EMBEDDING_DIM) -> bool:
    """Create the collection and keyword payload indexes; safe to call repeatedly."""
    if client is None:
        return False
    try:
        from qdrant_client import models
    except Exception as exc:  # qdrant-client is optional in local tests
        logger.warning("qdrant-client unavailable: %s", exc)
        return False

    try:
        exists = False
        if hasattr(client, "collection_exists"):
            exists = bool(client.collection_exists(collection))
        if not exists:
            client.create_collection(
                collection_name=collection,
                vectors_config=models.VectorParams(size=dim, distance=models.Distance.COSINE),
            )
        for field in PAYLOAD_INDEXES:
            try:
                client.create_payload_index(
                    collection_name=collection,
                    field_name=field,
                    field_schema=models.PayloadSchemaType.KEYWORD,
                )
            except Exception:  # index already exists / not supported by stub client
                continue
        return True
    except Exception as exc:
        logger.warning("qdrant schema init failed: %s", exc)
        return False
