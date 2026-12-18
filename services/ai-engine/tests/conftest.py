"""Shared pytest fixtures and deterministic test environment."""
from __future__ import annotations

import json
import os
import sys
import time
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from cryptography.fernet import Fernet  # noqa: E402

# deterministic secrets for tests, set before any project module is imported
os.environ["INTERNAL_HMAC_SECRET"] = "test_internal_hmac_secret"
os.environ["AI_PROFILE_ENCRYPTION_KEY"] = Fernet.generate_key().decode("utf-8")
os.environ["AI_ENGINE_DISABLE_REDIS"] = "1"
os.environ["AI_ENGINE_ENABLE_KAFKA"] = "0"
os.environ["AI_ENGINE_DISABLE_QDRANT"] = "1"
os.environ["AI_ENGINE_DISABLE_MYSQL"] = "1"

import pytest  # noqa: E402
from fastapi.testclient import TestClient  # noqa: E402

from core.config import settings  # noqa: E402
from core.internal_auth import compute_signature  # noqa: E402


def build_signed_headers(method: str, path: str, body: str = "",
                         timestamp: str | None = None, secret: str | None = None,
                         trace_id: str | None = None) -> dict[str, str]:
    ts = timestamp or str(int(time.time() * 1000))
    trace = trace_id or uuid.uuid4().hex
    signature = compute_signature(method, path, ts, trace, body,
                                  secret=secret if secret is not None else settings.hmac_secret)
    return {
        "X-Timestamp": ts,
        "X-Trace-Id": trace,
        "X-Signature": signature,
        "X-Deadline-Ms": "5000",
    }


def post_json(client: TestClient, path: str, payload: dict, headers: dict[str, str]):
    body = json.dumps(payload, ensure_ascii=False)
    signed = build_signed_headers("POST", path, body)
    merged = {**signed, **headers, "Content-Type": "application/json"}
    return client.post(path, content=body, headers=merged)


@pytest.fixture
def client():
    from main import app

    with TestClient(app) as test_client:
        yield test_client


@pytest.fixture
def signed():
    return build_signed_headers
