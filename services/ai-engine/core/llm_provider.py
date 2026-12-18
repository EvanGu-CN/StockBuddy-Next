"""Per-task LLM client resolution with BYOK profile support.

Plaintext API keys never leave this process: the Fernet ciphertext stored in
``ai_profiles`` is decrypted in memory only when a BYOK task arrives, and the
resulting client is scoped to that single task. SITE tasks keep using the
platform client untouched.
"""
from __future__ import annotations

import asyncio
from dataclasses import dataclass
from datetime import datetime
from typing import Any, Callable

from core import security_crypto
from core.config import settings
from core.llm_client import LLMClient


class ByokProfileError(RuntimeError):
    """Raised when a BYOK task cannot be bound to a usable user profile."""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code


@dataclass(frozen=True)
class ResolvedLLM:
    """The LLM client plus capability flags for one task."""

    client: Any
    thinking_enabled: bool = True
    web_search_enabled: bool = True
    model_name: str = ""


def fetch_active_profiles(user_id: int) -> list[dict[str, Any]]:
    """Return every active profile row of one user (ciphertext never decrypted here)."""
    import pymysql

    conn = pymysql.connect(
        host=settings.mysql_host,
        port=settings.mysql_port,
        user=settings.mysql_user,
        password=settings.mysql_password,
        database=settings.mysql_database,
        cursorclass=pymysql.cursors.DictCursor,
        connect_timeout=3,
        read_timeout=10,
    )
    try:
        with conn.cursor() as cursor:
            cursor.execute(
                "SELECT id, provider_name, api_base, model_name, api_key_ciphertext,"
                " thinking_enabled, web_search_enabled, updated_at"
                " FROM ai_profiles WHERE owner_user_id = %s AND is_active = 1",
                (int(user_id),),
            )
            return list(cursor.fetchall())
    finally:
        conn.close()


def pick_profile(rows: list[dict[str, Any]]) -> dict[str, Any] | None:
    """Deterministic winner among active rows: most recently updated, id breaks ties."""
    if not rows:
        return None
    return max(rows, key=lambda row: (
        row.get("updated_at") or datetime.min,
        row.get("id") or 0,
    ))


def make_task_resolver(default_client: Any,
                       loader: Callable[[int], list[dict[str, Any]]] = fetch_active_profiles,
                       client_factory: Callable[..., Any] = LLMClient):
    """Build the async ``(task) -> ResolvedLLM`` resolver shared by every runner."""

    async def resolve(task: dict[str, Any]) -> ResolvedLLM:
        source = str(task.get("aiSource") or task.get("ai_source") or "SITE").upper()
        if source != "BYOK":
            return ResolvedLLM(default_client)

        raw_user = task.get("userId") or task.get("user_id")
        try:
            user_id = int(raw_user)
        except (TypeError, ValueError):
            raise ByokProfileError(
                "BYOK_PROFILE_MISSING", "BYOK 任务缺少有效 userId") from None

        rows = await asyncio.to_thread(loader, user_id)
        row = pick_profile(rows)
        if row is None:
            raise ByokProfileError(
                "BYOK_PROFILE_MISSING",
                "未找到该用户的启用中 BYOK 模型配置，请先在「积分与设置」保存模型密钥")

        ciphertext = str(row.get("api_key_ciphertext") or "")
        try:
            api_key = security_crypto.open_secret(ciphertext)
        except ValueError as exc:
            raise ByokProfileError(
                "BYOK_KEY_INVALID",
                "BYOK 密钥无法解密（AI_PROFILE_ENCRYPTION_KEY 可能已更换），请重新保存 API Key") from exc

        client = client_factory(
            api_base=row.get("api_base"),
            api_key=api_key,
            model=row.get("model_name"),
        )
        return ResolvedLLM(
            client=client,
            thinking_enabled=bool(row.get("thinking_enabled", 1)),
            web_search_enabled=bool(row.get("web_search_enabled", 1)),
            model_name=str(row.get("model_name") or ""),
        )

    return resolve
