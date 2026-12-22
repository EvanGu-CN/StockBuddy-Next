"""Connectivity test endpoints for BYOK LLM and Search profiles."""
from __future__ import annotations

from core import security_crypto
from core.llm_client import LLMClient, LLMError, LLMResponse
from evidence.bundle import TRUST_EXTERNAL, EvidenceItem
from evidence.providers import TavilySearchProvider
from tests.conftest import post_json


def test_profile_connectivity_endpoints_require_hmac(client):
    cipher = security_crypto.seal("sk-secret-value-1234")
    r1 = client.post("/internal/v1/profiles/test-llm", json={
        "api_base": "https://api.example.com/v1",
        "model_name": "demo-model",
        "api_key_ciphertext": cipher,
    })
    r2 = client.post("/internal/v1/profiles/test-search", json={
        "provider_type": "DEEPSEEK",
        "api_base": "https://api.deepseek.com/v1/tools/search",
        "api_key_ciphertext": cipher,
    })
    assert r1.status_code == 401
    assert r2.status_code == 401


def test_test_llm_profile_unseals_and_never_leaks_key(client, monkeypatch):
    raw_key = "sk-very-secret-test-key-9876"
    cipher = security_crypto.seal(raw_key)
    seen_keys: list[str] = []

    async def fake_chat(self, messages, **kwargs):
        seen_keys.append(self._api_key)
        assert kwargs.get("thinking") is False
        assert kwargs.get("disable_thinking") is True
        return LLMResponse(content="OK", model="demo-model-v2")

    monkeypatch.setattr(LLMClient, "chat", fake_chat)

    ok_resp = post_json(client, "/internal/v1/profiles/test-llm", {
        "api_base": "https://api.example.com/v1",
        "model_name": "demo-model",
        "api_key_ciphertext": cipher,
    }, headers={})
    assert ok_resp.status_code == 200
    body = ok_resp.json()
    assert body["ok"] is True
    assert body["model"] == "demo-model-v2"
    assert seen_keys == [raw_key]
    assert raw_key not in ok_resp.text

    async def failing_chat(self, messages, **kwargs):
        raise LLMError(f"upstream rejected key {raw_key}")

    monkeypatch.setattr(LLMClient, "chat", failing_chat)
    err_resp = post_json(client, "/internal/v1/profiles/test-llm", {
        "api_base": "https://api.example.com/v1",
        "model_name": "demo-model",
        "api_key_ciphertext": cipher,
    }, headers={})
    assert err_resp.status_code == 200
    err_body = err_resp.json()
    assert err_body["ok"] is False
    assert raw_key not in err_resp.text
    assert "***" in err_body["message"]


def test_test_llm_profile_maps_upstream_error_to_chinese(client, monkeypatch):
    raw_key = "sk-very-secret-test-key-9876"
    cipher = security_crypto.seal(raw_key)

    async def failing_chat(self, messages, **kwargs):
        raise LLMError(
            'llm status 401: {"error":{"message":"Authentication Fails, Your api key: '
            f'{raw_key} is invalid"}}'
        )

    monkeypatch.setattr(LLMClient, "chat", failing_chat)
    resp = post_json(client, "/internal/v1/profiles/test-llm", {
        "api_base": "https://api.example.com/v1",
        "model_name": "demo-model",
        "api_key_ciphertext": cipher,
    }, headers={})
    body = resp.json()

    assert body["ok"] is False
    assert "401" in body["message"]
    assert "API Key" in body["message"]
    assert "llm status" not in body["message"]
    assert "{" not in body["message"]
    assert raw_key not in resp.text


def test_test_search_profile_maps_upstream_error_to_chinese(client, monkeypatch):
    raw_key = "tvly-secret-search-key-4321"
    cipher = security_crypto.seal(raw_key)

    async def failing_search(self, query, market, secid, config):
        raise RuntimeError(f'tavily status 401: {{"detail":"invalid api key {raw_key}"}}')

    monkeypatch.setattr(TavilySearchProvider, "_search_with_config", failing_search)
    resp = post_json(client, "/internal/v1/profiles/test-search", {
        "provider_type": "TAVILY",
        "api_base": "https://api.tavily.com/search",
        "search_topic": "finance",
        "api_key_ciphertext": cipher,
    }, headers={})
    body = resp.json()

    assert body["ok"] is False
    assert "401" in body["message"]
    assert "status" not in body["message"]
    assert "{" not in body["message"]
    assert raw_key not in resp.text


def test_test_search_profile_unseals_and_reports_hits(client, monkeypatch):
    raw_key = "tvly-secret-search-key-4321"
    cipher = security_crypto.seal(raw_key)

    async def fake_search(self, query, market, secid, config):
        assert config.api_key == raw_key
        assert config.provider_type == "TAVILY"
        return [
            EvidenceItem("w1", "EXTERNAL_WEB", TRUST_EXTERNAL, "贵州茅台公告", "分红方案", market, secid)
        ], False

    monkeypatch.setattr(TavilySearchProvider, "_search_with_config", fake_search)

    resp = post_json(client, "/internal/v1/profiles/test-search", {
        "provider_type": "TAVILY",
        "api_base": "https://api.tavily.com/search",
        "search_topic": "finance",
        "api_key_ciphertext": cipher,
    }, headers={})
    assert resp.status_code == 200
    body = resp.json()
    assert body["ok"] is True
    assert body["hits"] == 1
    assert raw_key not in resp.text
