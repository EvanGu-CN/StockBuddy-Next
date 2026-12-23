"""Runtime configuration, fully environment-driven (no old project paths)."""
from __future__ import annotations

import os
from dataclasses import dataclass


def _int(name: str, default: int) -> int:
    try:
        return int(os.getenv(name, str(default)))
    except ValueError:
        return default


def _float(name: str, default: float) -> float:
    try:
        return float(os.getenv(name, str(default)))
    except ValueError:
        return default


def _opt_max_tokens(name: str, default: int) -> int | None:
    """Parse max output token cap from env; ``<= 0`` means omit cap (model default)."""
    value = _int(name, default)
    return None if value <= 0 else value


def _csv(name: str, default: str) -> tuple[str, ...]:
    raw = os.getenv(name, default)
    return tuple(item.strip().lower() for item in raw.split(",") if item.strip())


@dataclass(frozen=True)
class Settings:
    mysql_host: str
    mysql_port: int
    mysql_database: str
    mysql_user: str
    mysql_password: str
    redis_host: str
    redis_port: int
    redis_password: str
    kafka_bootstrap: str
    kafka_group_id: str
    dispatch_topic: str
    event_topic: str
    dlq_topic: str
    job_dispatch_topic: str
    job_event_topic: str
    qdrant_host: str
    qdrant_port: int
    qdrant_collection: str
    embedding_api_base: str
    embedding_api_key: str
    embedding_model: str
    embedding_dim: int
    embedding_send_dimensions: bool
    hmac_secret: str
    fernet_key: str
    llm_api_base: str
    llm_api_key: str
    llm_model: str
    llm_fast_api_base: str
    llm_fast_api_key: str
    llm_fast_model: str
    llm_strong_api_base: str
    llm_strong_api_key: str
    llm_strong_model: str
    llm_fallback_api_base: str
    llm_fallback_api_key: str
    llm_fallback_model: str
    llm_max_retries: int
    llm_backoff_base_seconds: float
    llm_backoff_max_seconds: float
    llm_cb_failure_threshold: int
    llm_cb_recovery_seconds: float
    llm_provider_max_concurrency: int
    llm_http_timeout_seconds: float
    llm_report_max_tokens: int | None
    llm_worker_max_tokens: int | None
    multi_agent_max_rounds: int
    multi_agent_max_tool_calls: int
    multi_agent_tool_timeout_seconds: float
    multi_agent_worker_token_budget: int
    multi_agent_overall_timeout_seconds: float
    llm_valuation_stage1_max_tokens: int | None
    llm_valuation_stage1_thinking: bool
    llm_valuation_stage2_max_tokens: int | None
    llm_holding_health_max_tokens: int | None
    llm_ask_max_tokens: int | None
    tavily_api_key: str
    tavily_topic: str
    evidence_tool_max_rounds: int
    evidence_tool_max_calls: int
    evidence_tool_token_budget: int
    evidence_tool_per_timeout: float
    evidence_tool_total_timeout: float
    evidence_fetch_domains: tuple[str, ...]
    evidence_fetch_max_chars: int
    mcp_server_token: str
    mcp_client_url: str
    mcp_client_token: str
    mcp_client_allowed_tools: tuple[str, ...]
    mcp_client_timeout_seconds: float
    mcp_client_max_chars: int
    engine_version: str
    timezone: str
    service_port: int


def _build() -> Settings:
    return Settings(
        mysql_host=os.getenv("MYSQL_HOST", "127.0.0.1"),
        mysql_port=_int("MYSQL_PORT", 3306),
        mysql_database=os.getenv("MYSQL_DATABASE", "stockbuddy_v2"),
        mysql_user=os.getenv("MYSQL_USERNAME", "root"),
        mysql_password=os.getenv("MYSQL_PASSWORD", "change_me"),
        redis_host=os.getenv("REDIS_HOST", "127.0.0.1"),
        redis_port=_int("REDIS_PORT", 6379),
        redis_password=os.getenv("REDIS_PASSWORD", ""),
        kafka_bootstrap=os.getenv("KAFKA_BOOTSTRAP", "127.0.0.1:9092"),
        kafka_group_id=os.getenv("KAFKA_GROUP_ID", "stockbuddy-ai-engine"),
        dispatch_topic=os.getenv("KAFKA_DISPATCH_TOPIC", "stockbuddy.ai.task.dispatch"),
        event_topic=os.getenv("KAFKA_EVENT_TOPIC", "stockbuddy.ai.task.event"),
        dlq_topic=os.getenv("KAFKA_DLQ_TOPIC", "stockbuddy.ai.task.dlq"),
        job_dispatch_topic=os.getenv("KAFKA_JOB_DISPATCH_TOPIC", "stockbuddy.ai.job.dispatch"),
        job_event_topic=os.getenv("KAFKA_JOB_EVENT_TOPIC", "stockbuddy.ai.job.event"),
        qdrant_host=os.getenv("QDRANT_HOST", "127.0.0.1"),
        qdrant_port=_int("QDRANT_PORT", 6333),
        qdrant_collection=os.getenv("QDRANT_COLLECTION", "").strip(),
        embedding_model=os.getenv("EMBEDDING_MODEL", "").strip(),
        embedding_api_base=(os.getenv("EMBEDDING_API_BASE", "").strip()
                            or (os.getenv("LLM_API_BASE", "https://api.deepseek.com/v1")
                                if os.getenv("EMBEDDING_MODEL", "").strip() else "")),
        embedding_api_key=(os.getenv("EMBEDDING_API_KEY", "").strip()
                           or (os.getenv("LLM_API_KEY", "")
                               if os.getenv("EMBEDDING_MODEL", "").strip() else "")),
        embedding_dim=_int("EMBEDDING_DIM",
                           1024 if os.getenv("EMBEDDING_MODEL", "").strip() else 64),
        embedding_send_dimensions=os.getenv("EMBEDDING_SEND_DIMENSIONS", "0") == "1",
        hmac_secret=os.getenv("INTERNAL_HMAC_SECRET", "change_me_internal_hmac_secret"),
        fernet_key=os.getenv("AI_PROFILE_ENCRYPTION_KEY", ""),
        llm_api_base=os.getenv("LLM_API_BASE", "https://api.deepseek.com/v1"),
        llm_api_key=os.getenv("LLM_API_KEY", ""),
        llm_model=os.getenv("LLM_MODEL", "deepseek-chat"),
        llm_fast_api_base=os.getenv("LLM_FAST_API_BASE", "").strip(),
        llm_fast_api_key=os.getenv("LLM_FAST_API_KEY", "").strip(),
        llm_fast_model=os.getenv("LLM_FAST_MODEL", "").strip(),
        llm_strong_api_base=os.getenv("LLM_STRONG_API_BASE", "").strip(),
        llm_strong_api_key=os.getenv("LLM_STRONG_API_KEY", "").strip(),
        llm_strong_model=os.getenv("LLM_STRONG_MODEL", "").strip(),
        llm_fallback_api_base=os.getenv("LLM_FALLBACK_API_BASE", "https://api.deepseek.com/v1").strip(),
        llm_fallback_api_key=os.getenv("LLM_FALLBACK_API_KEY", "").strip(),
        llm_fallback_model=os.getenv("LLM_FALLBACK_MODEL", "deepseek-chat").strip(),
        llm_max_retries=max(0, _int("LLM_MAX_RETRIES", 2)),
        llm_backoff_base_seconds=max(0.0, _float("LLM_BACKOFF_BASE_SECONDS", 0.5)),
        llm_backoff_max_seconds=max(0.1, _float("LLM_BACKOFF_MAX_SECONDS", 4.0)),
        llm_cb_failure_threshold=max(1, _int("LLM_CB_FAILURE_THRESHOLD", 3)),
        llm_cb_recovery_seconds=max(1.0, _float("LLM_CB_RECOVERY_SECONDS", 30.0)),
        llm_provider_max_concurrency=max(1, _int("LLM_PROVIDER_MAX_CONCURRENCY", 8)),
        llm_http_timeout_seconds=_float("LLM_HTTP_TIMEOUT_SECONDS", 150.0),
        # 输出上限均支持环境变量覆盖；设为 0 或负数表示不传 max_tokens（不限制输出长度）
        llm_report_max_tokens=_opt_max_tokens("LLM_REPORT_MAX_TOKENS", 8192),
        llm_worker_max_tokens=_opt_max_tokens("LLM_WORKER_MAX_TOKENS", 4096),
        multi_agent_max_rounds=max(1, _int("MULTI_AGENT_MAX_ROUNDS", 3)),
        multi_agent_max_tool_calls=max(1, _int("MULTI_AGENT_MAX_TOOL_CALLS", 5)),
        multi_agent_tool_timeout_seconds=_float("MULTI_AGENT_TOOL_TIMEOUT_SECONDS", 15.0),
        multi_agent_worker_token_budget=max(0, _int("MULTI_AGENT_WORKER_TOKEN_BUDGET", 24000)),
        multi_agent_overall_timeout_seconds=_float("MULTI_AGENT_OVERALL_TIMEOUT_SECONDS", 180.0),
        llm_valuation_stage1_max_tokens=_opt_max_tokens("LLM_VALUATION_STAGE1_MAX_TOKENS", 8192),
        llm_valuation_stage1_thinking=os.getenv("LLM_VALUATION_STAGE1_THINKING", "0") == "1",
        llm_valuation_stage2_max_tokens=_opt_max_tokens("LLM_VALUATION_STAGE2_MAX_TOKENS", 2048),
        llm_holding_health_max_tokens=_opt_max_tokens("LLM_HOLDING_HEALTH_MAX_TOKENS", 2048),
        llm_ask_max_tokens=_opt_max_tokens("LLM_ASK_MAX_TOKENS", 4096),
        tavily_api_key=os.getenv("TAVILY_API_KEY", ""),
        tavily_topic=os.getenv("TAVILY_TOPIC", "finance"),
        # O-01 有界 tool loop：轮数 / 调用数 / token 预算 / 单工具与整包超时
        evidence_tool_max_rounds=_int("EVIDENCE_TOOL_MAX_ROUNDS", 3),
        evidence_tool_max_calls=_int("EVIDENCE_TOOL_MAX_CALLS", 8),
        evidence_tool_token_budget=max(0, _int("EVIDENCE_TOOL_TOKEN_BUDGET", 16000)),
        evidence_tool_per_timeout=_float("EVIDENCE_TOOL_PER_TIMEOUT", 8.0),
        evidence_tool_total_timeout=_float("EVIDENCE_TOOL_TOTAL_TIMEOUT", 25.0),
        # fetch_url 域名白名单：默认只放开公开财经/公告站点，空值表示全部拒绝
        evidence_fetch_domains=_csv(
            "EVIDENCE_FETCH_DOMAINS",
            "eastmoney.com,cninfo.com.cn,hkexnews.hk,sina.com.cn,stcn.com,cs.com.cn,10jqka.com.cn"),
        evidence_fetch_max_chars=_int("EVIDENCE_FETCH_MAX_CHARS", 2400),
        mcp_server_token=os.getenv("MCP_SERVER_TOKEN", "").strip(),
        mcp_client_url=os.getenv("MCP_CLIENT_URL", "").strip(),
        mcp_client_token=os.getenv("MCP_CLIENT_TOKEN", "").strip(),
        mcp_client_allowed_tools=_csv("MCP_CLIENT_ALLOWED_TOOLS", ""),
        mcp_client_timeout_seconds=max(1.0, _float("MCP_CLIENT_TIMEOUT_SECONDS", 8.0)),
        mcp_client_max_chars=max(200, _int("MCP_CLIENT_MAX_CHARS", 2000)),
        engine_version=os.getenv("ENGINE_VERSION", "v2.0.0"),
        timezone=os.getenv("APP_TIMEZONE", "Asia/Shanghai"),
        service_port=_int("AI_ENGINE_PORT", 8091),
    )


settings = _build()
