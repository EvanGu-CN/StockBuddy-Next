"""Per-user search profile resolution and multi-provider adapter tests."""
from __future__ import annotations

import json
from datetime import datetime

import httpx

from core import security_crypto
from core.search_provider import (SearchProfileError, make_search_resolver,
                                  pick_search_profile)
from evidence.bundle import TRUST_EXTERNAL
from evidence.providers import TavilySearchProvider
from evidence.tools import EvidenceToolbox

TASK = {
    "market": "A_SHARE",
    "secid": "1.600519",
    "stockName": "贵州茅台",
    "valuationMode": "QUICK",
    "userId": 7,
}


def sealed_search_row(*, row_id: int = 1, user_id: int = 7,
                      provider_name: str = "bocha-main",
                      provider_type: str = "BOCHA",
                      api_base: str = "https://api.bochaai.com/v1/web-search",
                      search_topic: str | None = None,
                      api_key: str = "bocha-secret-1234",
                      updated_at: datetime | None = None) -> dict:
    return {
        "id": row_id,
        "owner_user_id": user_id,
        "provider_name": provider_name,
        "provider_type": provider_type,
        "api_base": api_base,
        "search_topic": search_topic,
        "api_key_ciphertext": security_crypto.seal(api_key),
        "updated_at": updated_at or datetime(2026, 12, 18, 12, 0, 0),
    }


def test_pick_search_profile_rules():
    older = sealed_search_row(row_id=1, provider_name="older", updated_at=datetime(2026, 1, 1))
    newer = sealed_search_row(row_id=2, provider_name="newer", updated_at=datetime(2026, 2, 1))
    tie = sealed_search_row(row_id=9, provider_name="tie", updated_at=datetime(2026, 2, 1))

    assert pick_search_profile([]) is None
    assert pick_search_profile([older, newer])["provider_name"] == "newer"
    assert pick_search_profile([newer, tie])["provider_name"] == "tie"


async def test_search_resolver_decrypts_user_profile_and_isolates_users():
    store = {
        7: [sealed_search_row(user_id=7, provider_type="SERPER",
                              api_base="https://google.serper.dev/search",
                              api_key="serper-u7-key")],
        9: [sealed_search_row(user_id=9, provider_type="BRAVE",
                              api_base="https://api.search.brave.com/res/v1/web/search",
                              api_key="brave-u9-key")],
    }
    resolve = make_search_resolver("tvly-env-fallback", loader=lambda uid: store.get(uid, []))

    cfg7 = await resolve({"userId": 7})
    cfg9 = await resolve({"user_id": 9})
    cfg_other = await resolve({"userId": 99})

    assert cfg7 is not None and cfg7.provider_type == "SERPER" and cfg7.api_key == "serper-u7-key"
    assert cfg7.source == "USER"
    assert cfg9 is not None and cfg9.provider_type == "BRAVE" and cfg9.api_key == "brave-u9-key"
    assert cfg_other is not None and cfg_other.provider_type == "TAVILY"
    assert cfg_other.api_key == "tvly-env-fallback" and cfg_other.source == "ENV"


async def test_search_resolver_reports_invalid_ciphertext_and_handles_db_error():
    bad_row = sealed_search_row()
    bad_row["api_key_ciphertext"] = "not-a-valid-fernet-token"
    resolve_bad = make_search_resolver("tvly-env", loader=lambda uid: [bad_row])

    try:
        await resolve_bad({"userId": 7})
    except SearchProfileError as exc:
        assert exc.code == "SEARCH_KEY_INVALID"
    else:
        raise AssertionError("expected SearchProfileError")

    def broken_loader(uid: int):
        raise RuntimeError("mysql down")

    resolve_fallback = make_search_resolver("tvly-env", loader=broken_loader)
    cfg = await resolve_fallback({"userId": 7})
    assert cfg is not None and cfg.source == "ENV" and cfg.api_key == "tvly-env"


async def test_tavily_provider_executes_bocha_with_user_config():
    captured: list[dict] = []

    async def handler(request: httpx.Request) -> httpx.Response:
        captured.append({
            "method": request.method,
            "url": str(request.url),
            "auth": request.headers.get("authorization"),
            "body": json.loads(request.content),
        })
        return httpx.Response(200, json={
            "data": {
                "webPages": {
                    "value": [
                        {
                            "name": "贵州茅台年报简析",
                            "url": "https://finance.example.com/moutai?utm_source=test",
                            "summary": "营收稳健增长，分红率维持高位",
                        },
                    ],
                },
            },
        })

    resolver = make_search_resolver(
        "",
        loader=lambda uid: [sealed_search_row(provider_type="BOCHA", api_key="bocha-user-secret")],
    )
    provider = TavilySearchProvider(
        "", transport=httpx.MockTransport(handler), config_resolver=resolver,
    )
    outcome = await provider.gather(TASK)

    assert len(captured) == 2  # QUICK mode -> 2 queries
    assert captured[0]["method"] == "POST"
    assert captured[0]["url"] == "https://api.bochaai.com/v1/web-search"
    assert captured[0]["auth"] == "Bearer bocha-user-secret"
    assert captured[0]["body"]["summary"] is True
    assert len(outcome.items) == 1  # deduped by normalized url
    assert outcome.items[0].trust_level == TRUST_EXTERNAL
    assert outcome.items[0].title == "贵州茅台年报简析"
    assert outcome.detail["providerType"] == "BOCHA"
    assert outcome.detail["source"] == "USER"


async def test_tavily_provider_executes_serper_and_brave_via_toolbox():
    seen: list[dict] = []

    async def handler(request: httpx.Request) -> httpx.Response:
        seen.append({
            "method": request.method,
            "url": str(request.url),
            "headers": dict(request.headers),
        })
        if "serper.dev" in str(request.url):
            return httpx.Response(200, json={
                "organic": [
                    {"title": "Serper Result", "link": "https://example.com/serper", "snippet": "现金流充沛"},
                ],
            })
        return httpx.Response(200, json={
            "web": {
                "results": [
                    {"title": "Brave Result", "url": "https://example.com/brave", "description": "股息率稳定"},
                ],
            },
        })

    store = {
        7: [sealed_search_row(user_id=7, provider_type="SERPER",
                              api_base="https://google.serper.dev/search",
                              api_key="serper-key-7")],
        8: [sealed_search_row(user_id=8, provider_type="BRAVE",
                              api_base="https://api.search.brave.com/res/v1/web/search",
                              api_key="brave-key-8")],
    }
    resolver = make_search_resolver("", loader=lambda uid: store.get(uid, []))
    provider = TavilySearchProvider(
        "", transport=httpx.MockTransport(handler), config_resolver=resolver,
    )
    toolbox = EvidenceToolbox(tavily_provider=provider)

    serper_items, serper_detail = await toolbox.dispatch(
        "web_search", {**TASK, "userId": 7}, {"query": "贵州茅台 600519 现金流"},
    )
    brave_items, brave_detail = await toolbox.dispatch(
        "web_search", {**TASK, "userId": 8}, {"query": "贵州茅台 600519 股息"},
    )

    assert len(serper_items) == 1 and serper_items[0].url == "https://example.com/serper"
    assert serper_detail["providerType"] == "SERPER" and serper_detail["source"] == "USER"
    assert seen[0]["method"] == "POST"
    assert seen[0]["headers"].get("x-api-key") == "serper-key-7"

    assert len(brave_items) == 1 and brave_items[0].url == "https://example.com/brave"
    assert brave_detail["providerType"] == "BRAVE" and brave_detail["source"] == "USER"
    assert seen[1]["method"] == "GET"
    assert seen[1]["headers"].get("x-subscription-token") == "brave-key-8"
