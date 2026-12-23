"""Unit tests for LLMProviderChain routing, retry, circuit breaker, fallback & metrics."""
from __future__ import annotations

import json
import time
from types import SimpleNamespace

import httpx
import pytest
from fastapi.testclient import TestClient

from core import security_crypto
from core.internal_auth import compute_signature
from core.llm_client import LLMClient, LLMError, LLMResponse
from core.llm_provider import make_task_resolver
from core.llm_router import (
    LLMProviderChain,
    ProviderCircuitBreaker,
    ProviderMetrics,
    ProviderSpec,
    bind_llm_route,
    build_default_llm_chain,
)


def _mock_client(handler, *, api_base="http://mock.test/v1", api_key="sk-secret-value", model="m") -> LLMClient:
    return LLMClient(api_base=api_base, api_key=api_key, model=model,
                     transport=httpx.MockTransport(handler))


def _ok_json(content: str, *, model: str = "m", pt: int = 10, ct: int = 5) -> httpx.Response:
    return httpx.Response(200, json={
        "model": model,
        "choices": [{"message": {"content": content}, "finish_reason": "stop"}],
        "usage": {"prompt_tokens": pt, "completion_tokens": ct},
    })


async def test_task_tier_routing_selects_fast_strong_and_default():
    fast_client = _mock_client(lambda req: _ok_json("from-fast", model="fast-model"), model="fast-model")
    strong_client = _mock_client(lambda req: _ok_json("from-strong", model="strong-model"), model="strong-model")
    default_client = _mock_client(lambda req: _ok_json("from-default", model="default-model"), model="default-model")

    chain = LLMProviderChain(routes={
        "default": [ProviderSpec("primary", "http://d/v1", "k1", "default-model", client=default_client)],
        "fast": [ProviderSpec("fast", "http://f/v1", "k2", "fast-model", client=fast_client)],
        "strong": [ProviderSpec("strong", "http://s/v1", "k3", "strong-model", client=strong_client)],
    })

    r_fast = await bind_llm_route(chain, "fast").chat([{"role": "user", "content": "hi"}])
    r_strong = await bind_llm_route(chain, "strong").chat([{"role": "user", "content": "hi"}])
    r_default = await chain.chat([{"role": "user", "content": "hi"}])
    r_unknown = await bind_llm_route(chain, "nonexistent").chat([{"role": "user", "content": "hi"}])

    assert r_fast.content == "from-fast"
    assert r_strong.content == "from-strong"
    assert r_default.content == "from-default"
    assert r_unknown.content == "from-default"


async def test_exponential_backoff_retries_recover_on_primary_without_fallback():
    attempts = {"primary": 0, "fallback": 0}
    sleeps: list[float] = []

    def primary_handler(req: httpx.Request) -> httpx.Response:
        attempts["primary"] += 1
        if attempts["primary"] == 1:
            return httpx.Response(429, text="rate limited")
        if attempts["primary"] == 2:
            return httpx.Response(503, text="temporarily unavailable")
        return _ok_json("recovered", model="primary-m")

    def fallback_handler(req: httpx.Request) -> httpx.Response:
        attempts["fallback"] += 1
        return _ok_json("fallback", model="fb-m")

    async def fake_sleep(delay: float) -> None:
        sleeps.append(delay)

    metrics = ProviderMetrics()
    chain = LLMProviderChain(
        routes={"default": [
            ProviderSpec("primary", "http://p/v1", "kp", "primary-m",
                         client=_mock_client(primary_handler, model="primary-m")),
            ProviderSpec("fallback", "http://f/v1", "kf", "fb-m",
                         client=_mock_client(fallback_handler, model="fb-m")),
        ]},
        max_retries=2,
        backoff_base_seconds=0.5,
        backoff_max_seconds=4.0,
        metrics=metrics,
        sleep_fn=fake_sleep,
    )

    resp = await chain.chat([{"role": "user", "content": "hi"}])
    assert resp.content == "recovered"
    assert attempts == {"primary": 3, "fallback": 0}
    assert sleeps == [0.5, 1.0]
    snap = metrics.snapshot()
    assert {"provider": "primary", "model": "primary-m", "route": "default", "outcome": "retry", "count": 2} in snap["requests"]
    assert {"provider": "primary", "model": "primary-m", "route": "default", "outcome": "success", "count": 1} in snap["requests"]


async def test_primary_exhaustion_fails_over_to_fallback_and_records_metrics():
    attempts = {"primary": 0, "fallback": 0}
    sleeps: list[float] = []

    def primary_handler(req: httpx.Request) -> httpx.Response:
        attempts["primary"] += 1
        return httpx.Response(503, text="down")

    def fallback_handler(req: httpx.Request) -> httpx.Response:
        attempts["fallback"] += 1
        return _ok_json("from-fallback", model="deepseek-chat", pt=100, ct=40)

    async def fake_sleep(delay: float) -> None:
        sleeps.append(delay)

    metrics = ProviderMetrics()
    chain = LLMProviderChain(
        routes={"strong": [
            ProviderSpec("primary", "http://p/v1", "kp", "p-m",
                         client=_mock_client(primary_handler, model="p-m")),
            ProviderSpec("fallback", "http://f/v1", "kf", "deepseek-chat",
                         client=_mock_client(fallback_handler, model="deepseek-chat")),
        ]},
        max_retries=2,
        backoff_base_seconds=0.25,
        backoff_max_seconds=4.0,
        metrics=metrics,
        sleep_fn=fake_sleep,
    )

    resp = await chain.chat([{"role": "user", "content": "hi"}], route="strong")
    assert resp.content == "from-fallback"
    assert attempts == {"primary": 3, "fallback": 1}
    assert sleeps == [0.25, 0.5]
    snap = metrics.snapshot()
    assert {"fromProvider": "primary", "toProvider": "fallback", "route": "strong", "reason": "http_503", "count": 1} in snap["fallbacks"]
    assert {"provider": "fallback", "model": "deepseek-chat", "type": "prompt", "count": 100} in snap["tokens"]
    assert {"provider": "fallback", "model": "deepseek-chat", "type": "completion", "count": 40} in snap["tokens"]


async def test_non_retryable_401_skips_retry_and_immediately_fails_over():
    attempts = {"primary": 0, "fallback": 0}
    sleeps: list[float] = []

    def primary_handler(req: httpx.Request) -> httpx.Response:
        attempts["primary"] += 1
        return httpx.Response(401, text="invalid api key")

    def fallback_handler(req: httpx.Request) -> httpx.Response:
        attempts["fallback"] += 1
        return _ok_json("ok-fb", model="deepseek-chat")

    async def fake_sleep(delay: float) -> None:
        sleeps.append(delay)

    chain = LLMProviderChain(
        routes={"default": [
            ProviderSpec("primary", "http://p/v1", "bad-secret", "p-m",
                         client=_mock_client(primary_handler, api_key="bad-secret", model="p-m")),
            ProviderSpec("fallback", "http://f/v1", "good-secret", "deepseek-chat",
                         client=_mock_client(fallback_handler, api_key="good-secret", model="deepseek-chat")),
        ]},
        max_retries=2,
        sleep_fn=fake_sleep,
    )

    resp = await chain.chat([{"role": "user", "content": "hi"}])
    assert resp.content == "ok-fb"
    assert attempts == {"primary": 1, "fallback": 1}
    assert sleeps == []


async def test_circuit_breaker_opens_skips_primary_and_recovers_via_half_open():
    now = [100.0]
    primary_should_fail = [True]
    calls = {"primary": 0, "fallback": 0}

    def primary_handler(req: httpx.Request) -> httpx.Response:
        calls["primary"] += 1
        if primary_should_fail[0]:
            return httpx.Response(503, text="boom")
        return _ok_json("primary-healthy", model="p-m")

    def fallback_handler(req: httpx.Request) -> httpx.Response:
        calls["fallback"] += 1
        return _ok_json("fb-ok", model="fb-m")

    async def fake_sleep(delay: float) -> None:
        pass

    metrics = ProviderMetrics()
    chain = LLMProviderChain(
        routes={"default": [
            ProviderSpec("primary", "http://p/v1", "kp", "p-m",
                         client=_mock_client(primary_handler, model="p-m")),
            ProviderSpec("fallback", "http://f/v1", "kf", "fb-m",
                         client=_mock_client(fallback_handler, model="fb-m")),
        ]},
        max_retries=0,
        failure_threshold=2,
        recovery_timeout_seconds=30.0,
        metrics=metrics,
        sleep_fn=fake_sleep,
        clock=lambda: now[0],
    )

    # Two consecutive failures trip the circuit OPEN.
    assert (await chain.chat([{"role": "user", "content": "1"}])).content == "fb-ok"
    assert (await chain.chat([{"role": "user", "content": "2"}])).content == "fb-ok"
    assert metrics.snapshot()["circuitStates"]["primary"] == ProviderCircuitBreaker.OPEN
    assert calls["primary"] == 2

    # Within recovery window: primary must be skipped completely.
    now[0] += 10.0
    assert (await chain.chat([{"role": "user", "content": "3"}])).content == "fb-ok"
    assert calls["primary"] == 2
    assert calls["fallback"] == 3

    # After recovery window, probe fails -> circuit re-opens.
    now[0] += 25.0
    assert (await chain.chat([{"role": "user", "content": "4"}])).content == "fb-ok"
    assert calls["primary"] == 3
    assert metrics.snapshot()["circuitStates"]["primary"] == ProviderCircuitBreaker.OPEN

    # After another recovery window, probe succeeds -> circuit closes.
    now[0] += 35.0
    primary_should_fail[0] = False
    assert (await chain.chat([{"role": "user", "content": "5"}])).content == "primary-healthy"
    assert calls["primary"] == 4
    assert metrics.snapshot()["circuitStates"]["primary"] == ProviderCircuitBreaker.CLOSED


async def test_stream_events_failover_before_delta_and_no_retry_after_delta():
    calls = {"primary": 0, "fallback": 0}

    class ScriptedStreamClient:
        def __init__(self, mode: str) -> None:
            self._mode = mode

        async def stream_events(self, messages, **kwargs):
            if self._mode == "fail_before_delta":
                calls["primary"] += 1
                raise LLMError("llm status 503: down", status_code=503, retryable=True)
            if self._mode == "fail_after_delta":
                calls["primary"] += 1
                yield {"type": "delta", "content": "partial"}
                raise LLMError("llm http error: connection reset", retryable=True)
            calls["fallback"] += 1
            yield {"type": "delta", "content": "from-"}
            yield {"type": "delta", "content": "fallback"}
            yield {"type": "usage", "usage": {"prompt_tokens": 12, "completion_tokens": 8}, "model": "fb-m"}

    async def fake_sleep(delay: float) -> None:
        pass

    chain_pre = LLMProviderChain(
        routes={"fast": [
            ProviderSpec("primary", "http://p/v1", "kp", "p-m", client=ScriptedStreamClient("fail_before_delta")),
            ProviderSpec("fallback", "http://f/v1", "kf", "fb-m", client=ScriptedStreamClient("ok")),
        ]},
        max_retries=1,
        sleep_fn=fake_sleep,
    )
    events = [ev async for ev in bind_llm_route(chain_pre, "fast").stream_events([{"role": "user", "content": "hi"}])]
    assert "".join(ev["content"] for ev in events if ev["type"] == "delta") == "from-fallback"
    assert calls == {"primary": 2, "fallback": 1}

    calls["primary"] = 0
    calls["fallback"] = 0
    chain_mid = LLMProviderChain(
        routes={"fast": [
            ProviderSpec("primary", "http://p/v1", "kp", "p-m", client=ScriptedStreamClient("fail_after_delta")),
            ProviderSpec("fallback", "http://f/v1", "kf", "fb-m", client=ScriptedStreamClient("ok")),
        ]},
        max_retries=2,
        sleep_fn=fake_sleep,
    )
    received: list[str] = []
    with pytest.raises(LLMError):
        async for ev in chain_mid.stream_events([{"role": "user", "content": "hi"}], route="fast"):
            if ev["type"] == "delta":
                received.append(ev["content"])
    assert received == ["partial"]
    assert calls == {"primary": 1, "fallback": 0}


async def test_expired_deadline_aborts_retry_immediately():
    calls = {"primary": 0}

    class Always503:
        async def chat(self, messages, **kwargs):
            calls["primary"] += 1
            raise LLMError("llm status 503", status_code=503, retryable=True)

    chain = LLMProviderChain(
        routes={"default": [ProviderSpec("primary", "http://p/v1", "kp", "p-m", client=Always503())]},
        max_retries=3,
        time_ms_fn=lambda: 5000,
    )
    with pytest.raises(LLMError, match="deadline"):
        await chain.chat([{"role": "user", "content": "hi"}], deadline_epoch_ms=4000)
    assert calls["primary"] == 0


async def test_metrics_and_status_endpoints_never_expose_api_keys(monkeypatch):
    import main as main_module

    monkeypatch.setenv("AI_ENGINE_DISABLE_REDIS", "1")
    monkeypatch.setenv("AI_ENGINE_DISABLE_QDRANT", "1")
    monkeypatch.setenv("AI_ENGINE_DISABLE_MYSQL", "1")
    monkeypatch.setenv("AI_ENGINE_ENABLE_KAFKA", "0")

    secret_primary = "sk-TOP-SECRET-PRIMARY-KEY-99999"
    secret_fallback = "sk-TOP-SECRET-FALLBACK-KEY-88888"
    fake_cfg = SimpleNamespace(
        llm_api_base="https://primary.example.com/v1",
        llm_api_key=secret_primary,
        llm_model="primary-model",
        llm_fast_api_base="",
        llm_fast_api_key="",
        llm_fast_model="fast-model",
        llm_strong_api_base="",
        llm_strong_api_key="",
        llm_strong_model="strong-model",
        llm_fallback_api_base="https://api.deepseek.com/v1",
        llm_fallback_api_key=secret_fallback,
        llm_fallback_model="deepseek-chat",
        llm_http_timeout_seconds=30.0,
        llm_max_retries=1,
        llm_backoff_base_seconds=0.1,
        llm_backoff_max_seconds=1.0,
        llm_cb_failure_threshold=2,
        llm_cb_recovery_seconds=15.0,
        llm_provider_max_concurrency=4,
    )
    metrics = ProviderMetrics()
    chain = build_default_llm_chain(fake_cfg, metrics=metrics)
    metrics.record_request("primary", "primary-model", "strong", "success")
    metrics.record_fallback("primary", "fallback", "strong", "http_503")
    metrics.record_tokens("fallback", "deepseek-chat", 55, 25)
    metrics.record_latency_ms("fallback", "deepseek-chat", "strong", 420.0)

    # Ensure repr and status snapshot leak zero secrets
    assert secret_primary not in repr(chain._providers["primary"])
    assert secret_fallback not in repr(chain._providers["fallback"])

    app = main_module.create_app()
    with TestClient(app) as client:
        app.state.llm_chain = chain
        app.state.llm_metrics = metrics

        prom_resp = client.get("/metrics")
        assert prom_resp.status_code == 200
        assert "stockbuddy_ai_llm_requests_total" in prom_resp.text
        assert "stockbuddy_ai_llm_fallbacks_total" in prom_resp.text
        assert "stockbuddy_ai_llm_tokens_total" in prom_resp.text
        assert "stockbuddy_ai_llm_latency_ms_bucket" in prom_resp.text
        assert "stockbuddy_ai_llm_circuit_state" in prom_resp.text
        assert secret_primary not in prom_resp.text
        assert secret_fallback not in prom_resp.text

        ts = str(int(time.time() * 1000))
        deadline = str(int(time.time() * 1000) + 10_000)
        trace_id = "test-llm-status"
        sig = compute_signature("GET", "/internal/v1/llm/status", ts, trace_id, "")
        status_resp = client.get(
            "/internal/v1/llm/status",
            headers={
                "X-Timestamp": ts,
                "X-Deadline-Ms": deadline,
                "X-Trace-Id": trace_id,
                "X-Signature": sig,
            },
        )
        assert status_resp.status_code == 200
        body = status_resp.json()
        assert body["routes"]["fast"] == ["fast", "primary", "fallback"]
        assert body["routes"]["strong"] == ["strong", "primary", "fallback"]
        assert secret_primary not in json.dumps(body)
        assert secret_fallback not in json.dumps(body)


async def test_byok_resolution_bypasses_platform_provider_chain():
    chain = LLMProviderChain(routes={
        "default": [ProviderSpec("primary", "http://p/v1", "platform-key", "platform-model",
                                 client=_mock_client(lambda req: _ok_json("platform")))]
    })
    byok_calls: list[dict] = []

    def fake_factory(**kwargs):
        byok_calls.append(kwargs)
        return SimpleNamespace(chat=lambda *a, **k: LLMResponse(content="byok"))

    row = {
        "id": 1,
        "api_base": "https://user.example.com/v1",
        "model_name": "user-model",
        "api_key_ciphertext": security_crypto.seal("sk-user-byok-key"),
        "thinking_enabled": 0,
        "web_search_enabled": 0,
        "updated_at": None,
    }
    resolve = make_task_resolver(chain, loader=lambda uid: [row], client_factory=fake_factory)

    site_resolved = await resolve({"aiSource": "SITE", "userId": 1})
    assert site_resolved.client is chain

    byok_resolved = await resolve({"aiSource": "BYOK", "userId": 1})
    assert byok_resolved.client is not chain
    assert byok_resolved.model_name == "user-model"
    assert byok_calls == [{
        "api_base": "https://user.example.com/v1",
        "api_key": "sk-user-byok-key",
        "model": "user-model",
    }]
