"""HMAC-SHA256 verification for every /internal/v1/* endpoint.

Canonical string (must match Java HmacSigner):
    METHOD \\n PATH \\n TIMESTAMP \\n TRACE_ID \\n BODY
"""
from __future__ import annotations

import hashlib
import hmac
import time

from fastapi import HTTPException, Request, status

from core.config import settings

MAX_CLOCK_SKEW_MS = 30_000


def _canonical(method: str, path: str, timestamp: str, trace_id: str, body: str) -> str:
    return f"{method}\n{path}\n{timestamp}\n{trace_id}\n{body}"


def compute_signature(method: str, path: str, timestamp: str, trace_id: str, body: str,
                      secret: str | None = None) -> str:
    key = (secret if secret is not None else settings.hmac_secret).encode("utf-8")
    message = _canonical(method, path, timestamp, trace_id, body).encode("utf-8")
    return hmac.new(key, message, hashlib.sha256).hexdigest()


async def require_internal_auth(request: Request) -> None:
    timestamp = request.headers.get("X-Timestamp")
    trace_id = request.headers.get("X-Trace-Id")
    signature = request.headers.get("X-Signature")
    deadline = request.headers.get("X-Deadline-Ms")
    if not all([timestamp, trace_id, signature, deadline]):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED,
                            detail="missing internal auth headers")
    try:
        timestamp_ms = int(timestamp)
        deadline_ms = int(deadline)
    except (TypeError, ValueError):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED,
                            detail="invalid internal auth headers") from None

    now_ms = int(time.time() * 1000)
    if abs(now_ms - timestamp_ms) > MAX_CLOCK_SKEW_MS:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED,
                            detail="stale internal request")
    if deadline_ms <= 0:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED,
                            detail="invalid deadline")

    body_bytes = await request.body()
    body = body_bytes.decode("utf-8") if body_bytes else ""
    expected = compute_signature(request.method, request.url.path, timestamp, trace_id, body)
    if not hmac.compare_digest(expected, signature):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED,
                            detail="invalid signature")
    request.state.trace_id = trace_id
    request.state.deadline_ms = deadline_ms
