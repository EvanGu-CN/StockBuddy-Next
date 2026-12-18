"""Per-task web search profile resolution with Fernet decryption and env fallback.

Plaintext search API keys never leave this process: the Fernet ciphertext stored in
``search_profiles`` is decrypted in memory only when a task arrives, and tasks for
users without an active search profile fall back to the environment ``TAVILY_API_KEY``.
"""
from __future__ import annotations

import asyncio
import logging
from dataclasses import dataclass
from datetime import datetime
from typing import Any, Awaitable, Callable

from core import security_crypto
from core.config import settings

logger = logging.getLogger(__name__)

DEFAULT_SEARCH_ENDPOINTS: dict[str, str] = {
    "DEEPSEEK": "https://api.deepseek.com/v1/tools/search",
    "BAIDU": "https://qianfan.baidubce.com/v2/ai_search/web_search",
    "ZHIPU": "https://open.bigmodel.cn/api/paas/v4/web_search",
    "ALIYUN_IQS": "https://cloud-iqs.aliyuncs.com/search/unified",
    "BOCHA": "https://api.bochaai.com/v1/web-search",
    "METASO": "https://metaso.cn/api/v1/search",
    "TAVILY": "https://api.tavily.com/search",
    "SERPER": "https://google.serper.dev/search",
    "BRAVE": "https://api.search.brave.com/res/v1/web/search",
}

_DEFAULT_TOPICS: dict[str, str] = {
    "TAVILY": "finance",
    "ZHIPU": "search_pro",
    "ALIYUN_IQS": "CNAuto",
}


class SearchProfileError(RuntimeError):
    """Raised when a user's active search profile cannot be decrypted or used."""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code


@dataclass(frozen=True)
class ResolvedSearchConfig:
    """Resolved search credentials and endpoint metadata for a single task."""

    provider_type: str
    provider_name: str
    api_base: str
    api_key: str
    search_topic: str = "finance"
    source: str = "ENV"


def fetch_active_search_profiles(user_id: int) -> list[dict[str, Any]]:
    """Return every active search profile row for one user (ciphertext decrypted later)."""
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
                "SELECT id, provider_name, provider_type, api_base, search_topic,"
                " api_key_ciphertext, updated_at"
                " FROM search_profiles WHERE owner_user_id = %s AND is_active = 1",
                (int(user_id),),
            )
            return list(cursor.fetchall())
    finally:
        conn.close()


def pick_search_profile(rows: list[dict[str, Any]]) -> dict[str, Any] | None:
    """Deterministic winner among active rows: most recently updated, id breaks ties."""
    if not rows:
        return None
    return max(rows, key=lambda row: (
        row.get("updated_at") or datetime.min,
        row.get("id") or 0,
    ))


def make_search_resolver(
    default_tavily_key: str,
    default_tavily_topic: str = "finance",
    loader: Callable[[int], list[dict[str, Any]]] = fetch_active_search_profiles,
) -> Callable[[dict[str, Any]], Awaitable[ResolvedSearchConfig | None]]:
    """Build the async ``(task) -> ResolvedSearchConfig | None`` resolver."""

    env_key = str(default_tavily_key or "").strip()
    env_topic = str(default_tavily_topic or "finance").strip()

    async def resolve(task: dict[str, Any]) -> ResolvedSearchConfig | None:
        raw_user = task.get("userId") if task.get("userId") is not None else task.get("user_id")
        user_id: int | None = None
        if raw_user is not None and str(raw_user).strip() != "":
            try:
                user_id = int(raw_user)
            except (TypeError, ValueError):
                user_id = None

        if user_id is not None:
            rows: list[dict[str, Any]] = []
            try:
                rows = await asyncio.to_thread(loader, user_id)
            except Exception as exc:  # noqa: BLE001 - DB outage falls back to env config
                logger.warning("search_profiles lookup failed for user %s: %s", user_id, exc)
                rows = []

            row = pick_search_profile(rows)
            if row is not None:
                ciphertext = str(row.get("api_key_ciphertext") or "")
                try:
                    api_key = security_crypto.open_secret(ciphertext).strip()
                except ValueError as exc:
                    raise SearchProfileError(
                        "SEARCH_KEY_INVALID",
                        "搜索 API 密钥无法解密，请在「账号与设置」重新保存",
                    ) from exc

                provider_type = str(row.get("provider_type") or "TAVILY").strip().upper()
                if provider_type not in DEFAULT_SEARCH_ENDPOINTS:
                    provider_type = "TAVILY"
                api_base = str(row.get("api_base") or "").strip() or DEFAULT_SEARCH_ENDPOINTS[provider_type]
                topic = str(row.get("search_topic") or "").strip()
                if not topic and provider_type in _DEFAULT_TOPICS:
                    topic = _DEFAULT_TOPICS[provider_type]
                return ResolvedSearchConfig(
                    provider_type=provider_type,
                    provider_name=str(row.get("provider_name") or provider_type.lower()),
                    api_base=api_base,
                    api_key=api_key,
                    search_topic=topic,
                    source="USER",
                )

        if env_key:
            return ResolvedSearchConfig(
                provider_type="TAVILY",
                provider_name="env-tavily",
                api_base=DEFAULT_SEARCH_ENDPOINTS["TAVILY"],
                api_key=env_key,
                search_topic=env_topic,
                source="ENV",
            )
        return None

    return resolve
