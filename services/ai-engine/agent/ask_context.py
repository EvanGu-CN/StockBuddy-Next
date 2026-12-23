"""AskDYP Context Engineering: intent routing, multi-turn query rewrite & rolling summary.

Design principles:
* Deterministic fast-paths handle first-turn questions, greetings, and fallback cleanly with
  zero extra latency or LLM cost;
* Optional LLM-assisted rewrite/summary runs on the ``fast`` route with tight timeouts and
  strictly reports token usage so Java billing/observability never undercounts;
* Never invents company numbers or buy/sell price tiers during query rewriting or summarization.
"""
from __future__ import annotations

import asyncio
import re
from dataclasses import dataclass, field
from typing import Any

from core.llm_router import bind_llm_route

MAX_HISTORY_MESSAGES = 12
RECENT_HISTORY_KEEP = 8
HISTORY_CHAR_BUDGET = 4000
MAX_SUMMARY_CHARS = 900
MAX_REWRITE_CHARS = 120

_CHITCHAT_RE = re.compile(
    r"^(?:你好|您好|嗨|哈喽|早上好|下午好|晚上好|谢谢|多谢|感谢|辛苦了|明白|明白了|好的|好哒|收到|ok|okay|hi|hello|thanks|thank you|你是谁|你能做什么|你会什么|再见|拜拜)[!！。.,，?？~～\s]*$",
    re.IGNORECASE,
)

_PHILOSOPHY_TERMS = (
    "能力圈", "本分", "安全边际", "买股票就是买公司", "价值投资", "段永平",
    "平常心", "长期主义", "护城河是什么", "什么是护城河", "不做空", "不借钱",
    "商业模式怎么看", "什么叫好生意", "价值陷阱", "投资原则", "投资哲学",
)

_COMPANY_REF_TERMS = (
    "它", "这家", "该公司", "本公司", "公司", "标的", "股票", "股价",
    "营收", "营业收入", "净利", "净利润", "扣非", "现金流", "自由现金流",
    "roe", "roa", "eps", "bvps", "pe", "pb", "ps", "财报", "年报", "中报", "季报",
    "分红", "股息", "减值", "负债", "毛利", "毛利率", "净利率", "现价", "市值",
    "估值", "买1档", "买2档", "卖1档", "目标价", "买入价", "卖出价", "加仓", "减仓",
    "公告", "业绩", "订单", "产能", "同比", "环比",
)

_FOLLOWUP_MARKERS = (
    "它", "这家", "该公司", "那", "呢", "上面", "刚才", "前面", "继续",
    "展开", "再说说", "还有", "为什么", "怎么看", "对比", "变化", "呢？",
)


@dataclass(frozen=True)
class AskIntent:
    intent: str
    need_rag: bool
    need_fundamentals: bool
    need_quote: bool
    reason: str


@dataclass(frozen=True)
class QueryRewriteResult:
    query: str
    rewritten: bool
    method: str = "none"
    usage: dict[str, int] = field(default_factory=dict)


@dataclass(frozen=True)
class CompressedHistory:
    recent: list[dict[str, str]]
    summary: str = ""
    total_count: int = 0
    compressed_count: int = 0
    method: str = "none"
    usage: dict[str, int] = field(default_factory=dict)


def _extract_usage(response: Any) -> dict[str, int]:
    pt = int(getattr(response, "prompt_tokens", 0) or 0)
    ct = int(getattr(response, "completion_tokens", 0) or 0)
    if pt == 0 and ct == 0:
        raw = getattr(response, "usage", None) or {}
        if isinstance(raw, dict):
            pt = int(raw.get("prompt_tokens", raw.get("input_tokens", 0)) or 0)
            ct = int(raw.get("completion_tokens", raw.get("output_tokens", 0)) or 0)
    return {"prompt_tokens": pt, "completion_tokens": ct} if (pt or ct) else {}


def _clean_code(secid: str) -> str:
    text = str(secid or "").strip()
    return text.split(".")[-1] if "." in text else text


def classify_ask_intent(
    question: str,
    *,
    unbound: bool = False,
    stock_name: str = "",
    secid: str = "",
) -> AskIntent:
    """Lightweight retrieval-intent router for AskDYP (never triggers paid async tasks)."""
    if unbound:
        return AskIntent(
            intent="UNBOUND_PHILOSOPHY",
            need_rag=False,
            need_fundamentals=False,
            need_quote=False,
            reason="unbound_mode",
        )
    text = " ".join(str(question or "").split())
    lowered = text.lower()
    if len(text) <= 24 and _CHITCHAT_RE.match(text):
        return AskIntent(
            intent="CHITCHAT",
            need_rag=False,
            need_fundamentals=False,
            need_quote=False,
            reason="greeting_or_ack",
        )

    code = _clean_code(secid)
    mentions_bound = bool(
        (stock_name and stock_name.strip() and stock_name.strip() in text)
        or (code and len(code) >= 5 and code in text)
    )
    mentions_company_term = any(term in lowered for term in _COMPANY_REF_TERMS)
    mentions_philosophy = any(term in text for term in _PHILOSOPHY_TERMS)

    if mentions_philosophy and not mentions_bound and not mentions_company_term:
        return AskIntent(
            intent="PHILOSOPHY_GENERAL",
            need_rag=False,
            need_fundamentals=False,
            need_quote=False,
            reason="general_philosophy_without_company_terms",
        )

    return AskIntent(
        intent="COMPANY_RESEARCH",
        need_rag=True,
        need_fundamentals=True,
        need_quote=True,
        reason="default_bound_research",
    )


def normalize_history(raw_history: Any) -> list[dict[str, str]]:
    if not isinstance(raw_history, list):
        return []
    cleaned: list[dict[str, str]] = []
    for item in raw_history:
        if not isinstance(item, dict):
            continue
        role = str(item.get("role") or "").strip().lower()
        content = str(item.get("content") or "").strip()
        if role in ("user", "assistant") and content:
            cleaned.append({"role": role, "content": content})
    return cleaned


def _history_chars(messages: list[dict[str, str]]) -> int:
    return sum(len(item["content"]) for item in messages)


def deterministic_summarize_history(older: list[dict[str, str]], max_chars: int = MAX_SUMMARY_CHARS) -> str:
    """Lossless-style deterministic bullet summary when LLM summary is disabled or fails."""
    if not older:
        return ""
    lines: list[str] = []
    for item in older:
        prefix = "用户" if item["role"] == "user" else "助手"
        snippet = " ".join(item["content"].split())
        if len(snippet) > 100:
            snippet = snippet[:97] + "..."
        lines.append(f"- {prefix}：{snippet}")
    joined = "\n".join(lines)
    if len(joined) <= max_chars:
        return joined
    # Keep head and tail bullets if very long
    kept: list[str] = []
    used = 0
    for line in reversed(lines):
        cost = len(line) + (1 if kept else 0)
        if used + cost > max_chars - 24 and kept:
            break
        kept.append(line)
        used += cost
    kept.reverse()
    omitted = len(lines) - len(kept)
    prefix = f"- （更早 {omitted} 条已省略）\n" if omitted > 0 else ""
    return (prefix + "\n".join(kept))[:max_chars]


def _split_history(cleaned: list[dict[str, str]]) -> tuple[list[dict[str, str]], list[dict[str, str]]]:
    if len(cleaned) <= MAX_HISTORY_MESSAGES and _history_chars(cleaned) <= HISTORY_CHAR_BUDGET:
        return [], cleaned
    keep_count = min(RECENT_HISTORY_KEEP, len(cleaned))
    if len(cleaned) <= RECENT_HISTORY_KEEP:
        # Short turn count but very large text volume: keep latest turns fitting budget (at least 2).
        total = 0
        kept_idx = len(cleaned)
        for idx in range(len(cleaned) - 1, -1, -1):
            msg_len = len(cleaned[idx]["content"])
            if total + msg_len > HISTORY_CHAR_BUDGET and (len(cleaned) - kept_idx) >= 2:
                break
            total += msg_len
            kept_idx = idx
        if kept_idx == 0 and len(cleaned) > 2:
            kept_idx = len(cleaned) - 2
        return cleaned[:kept_idx], cleaned[kept_idx:]
    older = cleaned[:-keep_count]
    recent = cleaned[-keep_count:]
    while len(recent) > 2 and _history_chars(recent) > HISTORY_CHAR_BUDGET:
        older.append(recent.pop(0))
    return older, recent


async def compress_history(
    raw_history: Any,
    *,
    llm: Any | None = None,
    stock_name: str = "",
    enable_llm: bool = True,
    deadline_epoch_ms: int | None = None,
) -> CompressedHistory:
    cleaned = normalize_history(raw_history)
    total = len(cleaned)
    older, recent = _split_history(cleaned)
    if not older:
        return CompressedHistory(
            recent=recent,
            summary="",
            total_count=total,
            compressed_count=0,
            method="none",
        )

    fallback_summary = deterministic_summarize_history(older, max_chars=MAX_SUMMARY_CHARS)
    if enable_llm and llm is not None and hasattr(llm, "chat"):
        transcript = "\n".join(
            f"{'用户' if m['role'] == 'user' else '助手'}：{m['content'][:400]}"
            for m in older[-16:]
        )
        scope_note = f"（当前讨论标的：{stock_name}）" if stock_name else ""
        messages = [
            {
                "role": "system",
                "content": (
                    "你是投研对话摘要助手。请把以下较早的多轮对话压缩为简短中文要点摘要"
                    f"（不超过 {MAX_SUMMARY_CHARS} 字，3~6 条短句）。"
                    "硬性规则：只保留已讨论的问题、关注指标与结论线索；严禁编造新数字；"
                    "严禁写入任何具体买入价、卖出价、目标价或档位建议。"
                ),
            },
            {
                "role": "user",
                "content": f"较早对话{scope_note}：\n{transcript}",
            },
        ]
        try:
            response = await asyncio.wait_for(
                bind_llm_route(llm, "fast").chat(
                    messages,
                    streaming=False,
                    temperature=0.1,
                    web_search=False,
                    thinking=False,
                    disable_thinking=True,
                    max_tokens=240,
                    deadline_epoch_ms=deadline_epoch_ms,
                ),
                timeout=3.0,
            )
            summary = str(getattr(response, "content", "") or "").strip()
            if summary:
                return CompressedHistory(
                    recent=recent,
                    summary=summary[:MAX_SUMMARY_CHARS],
                    total_count=total,
                    compressed_count=len(older),
                    method="llm",
                    usage=_extract_usage(response),
                )
        except Exception:
            pass

    return CompressedHistory(
        recent=recent,
        summary=fallback_summary,
        total_count=total,
        compressed_count=len(older),
        method="deterministic",
    )


def needs_query_rewrite(question: str, history: list[dict[str, str]], stock_name: str = "") -> bool:
    if not history:
        return False
    text = str(question or "").strip()
    if not text:
        return False
    if any(marker in text for marker in _FOLLOWUP_MARKERS):
        return True
    name = str(stock_name or "").strip()
    if len(text) <= 18 and (not name or name not in text):
        return True
    return False


def deterministic_rewrite_query(
    question: str,
    history: list[dict[str, str]],
    stock_name: str = "",
) -> str:
    """Resolve follow-up pronouns and inject recent user topic context without an LLM call."""
    text = " ".join(str(question or "").split())
    parts: list[str] = []
    name = str(stock_name or "").strip()
    if name and name not in text:
        parts.append(name)

    recent_users = [
        " ".join(item["content"].split())
        for item in history
        if item.get("role") == "user" and item.get("content")
    ][-2:]
    for prev in recent_users:
        short = prev[:36]
        if short and short not in text:
            parts.append(short)
    parts.append(text)
    merged = " ".join(parts)
    return merged[:MAX_REWRITE_CHARS].strip()


async def rewrite_retrieval_query(
    question: str,
    history: list[dict[str, str]],
    *,
    stock_name: str = "",
    llm: Any | None = None,
    enable_llm: bool = True,
    deadline_epoch_ms: int | None = None,
) -> QueryRewriteResult:
    cleaned_q = " ".join(str(question or "").split())
    if not needs_query_rewrite(cleaned_q, history, stock_name):
        return QueryRewriteResult(query=question, rewritten=False, method="none")

    fallback = deterministic_rewrite_query(cleaned_q, history, stock_name)
    if enable_llm and llm is not None and hasattr(llm, "chat"):
        recent_ctx = "\n".join(
            f"{'用户' if m['role'] == 'user' else '助手'}：{m['content'][:200]}"
            for m in history[-4:]
        )
        scope_label = stock_name.strip() if stock_name else "当前标的"
        messages = [
            {
                "role": "system",
                "content": (
                    "你是检索词改写器。根据近期对话上下文，将用户的追问改写为一条独立、完整、"
                    f"适合财报与公告检索的中文查询语句（聚焦 {scope_label}）。"
                    "只输出改写后的查询词本身，不超过 60 字，不要解释，不要加引号或编号。"
                ),
            },
            {
                "role": "user",
                "content": f"近期对话：\n{recent_ctx}\n\n当前追问：{cleaned_q}",
            },
        ]
        try:
            response = await asyncio.wait_for(
                bind_llm_route(llm, "fast").chat(
                    messages,
                    streaming=False,
                    temperature=0.0,
                    web_search=False,
                    thinking=False,
                    disable_thinking=True,
                    max_tokens=80,
                    deadline_epoch_ms=deadline_epoch_ms,
                ),
                timeout=2.5,
            )
            rewritten = " ".join(str(getattr(response, "content", "") or "").split()).strip(" \"'“”")
            if rewritten and len(rewritten) <= MAX_REWRITE_CHARS:
                return QueryRewriteResult(
                    query=rewritten,
                    rewritten=True,
                    method="llm",
                    usage=_extract_usage(response),
                )
        except Exception:
            pass

    return QueryRewriteResult(query=fallback, rewritten=True, method="deterministic")
