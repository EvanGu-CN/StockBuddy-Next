"""BYOK profile resolution: real Fernet decryption, selection rule and user isolation."""
from __future__ import annotations

from datetime import datetime

from core import security_crypto
from core.llm_provider import ByokProfileError, make_task_resolver, pick_profile


def sealed_row(*, row_id: int = 1, user_id: int = 3, model: str = "deepseek-v4.1-flash",
               updated_at: datetime | None = None, api_key: str = "sk-real-key-123456",
               thinking: int = 1, web_search: int = 0) -> dict:
    return {
        "id": row_id,
        "owner_user_id": user_id,
        "provider_name": "volcano",
        "api_base": "https://ark.example.com/api/v3",
        "model_name": model,
        "api_key_ciphertext": security_crypto.seal(api_key),
        "thinking_enabled": thinking,
        "web_search_enabled": web_search,
        "updated_at": updated_at or datetime(2026, 12, 4, 10, 13, 37),
    }


class RecordingFactory:
    def __init__(self):
        self.calls: list[dict] = []

    def __call__(self, **kwargs):
        self.calls.append(kwargs)
        return ("client", kwargs)


async def test_site_task_ignores_profiles_and_uses_default_client():
    def loader(user_id):
        raise AssertionError("SITE task must never touch ai_profiles")

    factory = RecordingFactory()
    resolve = make_task_resolver("default-client", loader=loader, client_factory=factory)

    resolved = await resolve({"aiSource": "SITE", "userId": 3})

    assert resolved.client == "default-client"
    assert factory.calls == []


async def test_byok_task_decrypts_ciphertext_and_builds_profile_client():
    factory = RecordingFactory()
    resolve = make_task_resolver("default-client", loader=lambda uid: [sealed_row(thinking=1, web_search=0)],
                                 client_factory=factory)

    resolved = await resolve({"aiSource": "BYOK", "userId": 3})

    assert factory.calls == [{"api_base": "https://ark.example.com/api/v3",
                              "api_key": "sk-real-key-123456",
                              "model": "deepseek-v4.1-flash"}]
    assert resolved.model_name == "deepseek-v4.1-flash"
    assert resolved.thinking_enabled is True
    assert resolved.web_search_enabled is False


async def test_byok_prefers_most_recently_saved_profile():
    """回归:最新保存的配置生效 —— 用户配置的火山模型必须胜出。"""
    rows = [
        sealed_row(row_id=1, model="deepseek-chat", updated_at=datetime(2026, 12, 4, 10, 12, 39)),
        sealed_row(row_id=2, model="deepseek-v4.1-flash", updated_at=datetime(2026, 12, 4, 10, 13, 37)),
    ]
    factory = RecordingFactory()
    resolve = make_task_resolver(None, loader=lambda uid: rows, client_factory=factory)

    resolved = await resolve({"aiSource": "BYOK", "userId": 3})

    assert resolved.model_name == "deepseek-v4.1-flash"
    assert factory.calls[0]["model"] == "deepseek-v4.1-flash"


def test_pick_profile_rules():
    older = sealed_row(row_id=1, model="older", updated_at=datetime(2026, 1, 1))
    newer = sealed_row(row_id=2, model="newer", updated_at=datetime(2026, 2, 1))
    same_time = sealed_row(row_id=9, model="tie", updated_at=datetime(2026, 2, 1))

    assert pick_profile([]) is None
    assert pick_profile([older, newer])["model_name"] == "newer"
    assert pick_profile([newer, older])["model_name"] == "newer"
    # same updated_at -> larger id wins
    assert pick_profile([newer, same_time])["model_name"] == "tie"


async def test_byok_missing_profile_raises_typed_error():
    resolve = make_task_resolver(None, loader=lambda uid: [], client_factory=RecordingFactory())

    for task in ({"aiSource": "BYOK", "userId": 3}, {"aiSource": "BYOK"}, {"aiSource": "BYOK", "userId": "x"}):
        try:
            await resolve(task)
        except ByokProfileError as exc:
            assert exc.code == "BYOK_PROFILE_MISSING"
        else:
            raise AssertionError("expected ByokProfileError")


async def test_byok_undecryptable_ciphertext_reports_key_invalid():
    row = sealed_row()
    row["api_key_ciphertext"] = "garbage-not-a-fernet-token"
    resolve = make_task_resolver(None, loader=lambda uid: [row], client_factory=RecordingFactory())

    try:
        await resolve({"aiSource": "BYOK", "userId": 3})
    except ByokProfileError as exc:
        assert exc.code == "BYOK_KEY_INVALID"
        assert "重新保存" in str(exc)
    else:
        raise AssertionError("expected ByokProfileError")


async def test_byok_resolution_is_user_scoped():
    """A/H 与用户隔离同理:用户 3 的解析绝不能读到用户 2 的密钥。"""
    store = {
        2: [sealed_row(row_id=21, user_id=2, model="user2-model", api_key="sk-user2-key")],
        3: [sealed_row(row_id=31, user_id=3, model="user3-model", api_key="sk-user3-key")],
    }
    seen: list[int] = []

    def loader(user_id):
        seen.append(user_id)
        return store[user_id]

    factory = RecordingFactory()
    resolve = make_task_resolver(None, loader=loader, client_factory=factory)

    resolved3 = await resolve({"aiSource": "BYOK", "userId": 3})
    resolved2 = await resolve({"aiSource": "BYOK", "userId": 2})

    assert seen == [3, 2]
    assert factory.calls[0]["api_key"] == "sk-user3-key"
    assert factory.calls[1]["api_key"] == "sk-user2-key"
    assert resolved3.model_name == "user3-model"
    assert resolved2.model_name == "user2-model"


async def test_byok_accepts_snake_case_task_keys():
    """Ask-DYP SSE 载荷用 snake_case，估值 Kafka 载荷用 camelCase，两者都要认。"""
    factory = RecordingFactory()
    resolve = make_task_resolver(None, loader=lambda uid: [sealed_row()], client_factory=factory)

    resolved = await resolve({"ai_source": "BYOK", "user_id": 3})

    assert resolved.model_name == "deepseek-v4.1-flash"
