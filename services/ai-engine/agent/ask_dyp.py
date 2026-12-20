"""Ask DYP ("问段永平") interactive streaming runner.

This is the one AI capability that does **not** go through Kafka: token-level output is
forwarded to the browser as Server-Sent Events by Java, which charges points per round and
refunds on failure.

Hard rules enforced here:

* retrieval is strictly scoped to ``(context_market, context_secid)`` — an A-share context
  never reads HK evidence and vice versa;
* the quote snapshot is read-only context, never a source of numbers the model may invent;
* the model must never output concrete buy/sell price tiers: a final answer that mentions
  one is rejected with ``PRICE_TIER_BLOCKED`` so the Java side can refund the round.
"""
from __future__ import annotations

import asyncio
import re
from typing import Any, AsyncIterator, Awaitable, Callable

from core.llm_client import LLMError
from core.llm_provider import ByokProfileError, ResolvedLLM, make_task_resolver
from rag.hybrid_retriever import validate_scope

PROMPT_VERSION = "ask-dyp-v1"
MAX_HISTORY_MESSAGES = 12

SYSTEM_PROMPT = """你是「问段永平」式的价值投资对话助手，遵循以下思考框架：
1. 本分与长期主义：先看企业本身，再看价格；买股票就是买公司的一部分；
2. 能力圈：不懂就不下结论，明确说出「超出能力圈」或「数据不足」；
3. 安全边际与商业模式：关注护城河、现金流质量、资本配置与竞争格局；
4. 逆向与平常心：不预测短期涨跌，不追逐市场情绪；
5. 纪律：只做定性分析框架的讨论，严禁给出任何具体的买入价、卖出价、目标价或分档建议。

输出要求：
- 中文回答，结构清晰，充分展开商业模式与风险分析；
- 引用证据时使用 [chunk_uid] 标注来源；
- 证据不足时明确说明「现有证据不足以支撑结论」，不得编造数字。"""

_SCHEMA_KEYS = re.compile(r"(buy_price|sell_price|buy_level|sell_level|buyprice|sellprice)", re.I)
_TIER_TERMS = re.compile(r"(买\s*[1-5]\s*档|卖\s*[1-5]\s*档|买入价|卖出价|目标价|建仓价|加仓价|减仓价)")
_PRICE_NEAR_TERM = re.compile(
    r"(?:买\s*[1-5]\s*档|卖\s*[1-5]\s*档|买入价|卖出价|目标价|建仓价|加仓价|减仓价)[^。！？!\n；;]{0,16}(?:\d+(?:\.\d+)?)"
    r"|(?:\d+(?:\.\d+)?)[^。！？!\n；;]{0,12}(?:买入价|卖出价|目标价|建仓价|加仓价|减仓价|买\s*[1-5]\s*档|卖\s*[1-5]\s*档)"
)
_REFUSAL_MARKER = re.compile(
    r"(不能|无法|不做|不会|严禁|从不|绝不|不给出|不提供|不推荐|不建议|不设|不讨论|拒绝|禁止|谈不上|不构成|无关|不是投资语言)"
)


def contains_forbidden_price_tier(answer: str) -> bool:
    """Block concrete buy/sell tiers or target prices while allowing polite policy refusals."""
    text = str(answer or "")
    if _SCHEMA_KEYS.search(text):
        return True
    has_tier_term = False
    for clause in re.split(r"[。！？!\n；;]+", text):
        if not _TIER_TERMS.search(clause):
            continue
        has_tier_term = True
        # Neutralize tier-index digits ("买1档"/"卖2档") before checking for concrete price numbers.
        normalized = re.sub(r"[买卖]\s*[1-5]\s*档", "__TIER__", clause)
        if _PRICE_NEAR_TERM.search(normalized) or re.search(
            r"__TIER__[^。！？!\n；;]{0,16}(?:\d+(?:\.\d+)?)|(?:\d+(?:\.\d+)?)[^。！？!\n；;]{0,12}__TIER__",
            normalized,
        ):
            return True
    if not has_tier_term:
        return False
    # No concrete price numbers appeared near any tier term: allow only when the response
    # explicitly carries a policy-refusal / discipline stance.
    return not bool(_REFUSAL_MARKER.search(text))


class AskDypRunner:
    """Streams ``citation`` / ``delta`` / ``done`` / ``error`` events for one round."""

    def __init__(self, retriever: Any, llm_client: Any | None = None,
                 quote_provider: Callable[[str, str], Awaitable[dict[str, Any]]] | None = None,
                 top_k: int = 6,
                 llm_resolver: Callable[[dict[str, Any]], Awaitable[ResolvedLLM]] | None = None,
                 fundamental_provider: Any | None = None,
                 max_tokens: int | None = 4096) -> None:
        self._retriever = retriever
        self._llm = llm_client
        self._quote_provider = quote_provider
        self._top_k = top_k
        self._llm_resolver = llm_resolver or make_task_resolver(llm_client)
        self._fundamental_provider = fundamental_provider
        self._max_tokens = (None if max_tokens is None or int(max_tokens) <= 0
                            else max(200, int(max_tokens)))

    async def stream(self, request: dict[str, Any]) -> AsyncIterator[dict[str, Any]]:
        market = str(request.get("market") or "").strip()
        secid = str(request.get("secid") or "").strip()
        question = str(request.get("question") or "").strip()
        if not question:
            yield _event("error", {"code": "QUESTION_EMPTY", "message": "问题不能为空"})
            return
        unbound = market == "" and secid == ""
        if not unbound:
            try:
                # raises ValueError for anything that is not a valid A/H pair
                validate_scope(market, secid)
            except ValueError as exc:
                yield _event("error", {"code": "INVALID_SCOPE", "message": str(exc)})
                return

        hits = [] if unbound else self._retrieve(question, market, secid, request.get("user_id"))
        fundamentals_item = None if unbound else await self._fundamentals(
            market, secid, str(request.get("stock_name") or "")
        )
        citations = [_citation(hit) for hit in hits]
        if fundamentals_item is not None:
            citations.insert(0, fundamentals_item["citation"])
        for citation in citations:
            yield _event("citation", citation)

        try:
            resolved = await self._llm_resolver(request)
        except ByokProfileError as exc:
            yield _event("error", {"code": exc.code, "message": str(exc)})
            return
        llm = resolved.client
        if llm is None:
            yield _event("error", {"code": "LLM_UNAVAILABLE", "message": "未配置可用的推理模型"})
            return

        quote = {} if unbound else await self._quote(market, secid, request.get("quote_snapshot"))
        messages = self._messages(
            request, market, secid, question, hits, quote,
            unbound=unbound, fundamentals_line=fundamentals_item["line"] if fundamentals_item else None,
        )

        parts: list[str] = []
        usage: dict[str, Any] = {}
        model_name = ""
        try:
            async for item in llm.stream_events(
                messages,
                temperature=0.3,
                web_search=False,
                thinking=False,
                disable_thinking=True,
                max_tokens=self._max_tokens,
                deadline_epoch_ms=request.get("deadline_epoch_ms"),
            ):
                if item.get("type") == "delta":
                    content = str(item.get("content") or "")
                    if content:
                        parts.append(content)
                        yield _event("delta", {"content": content})
                elif item.get("type") == "usage":
                    usage = item.get("usage") or {}
                    model_name = str(item.get("model") or "")
        except LLMError as exc:
            yield _event("error", {"code": "LLM_ERROR", "message": str(exc)})
            return
        except Exception as exc:  # never leak a traceback into the SSE stream
            yield _event("error", {"code": "LLM_ERROR", "message": str(exc)})
            return

        answer = "".join(parts).strip()
        if not answer:
            yield _event("error", {"code": "EMPTY_ANSWER", "message": "模型未返回内容"})
            return
        if contains_forbidden_price_tier(answer):
            yield _event("error", {
                "code": "PRICE_TIER_BLOCKED",
                "message": "回答包含具体买卖档位/目标价，已按纪律拦截",
            })
            return

        yield _event("done", {
            "content": answer,
            "citations": citations,
            "usage": _usage(usage),
            "modelName": model_name,
            "promptVersion": PROMPT_VERSION,
            "market": None if unbound else market,
            "secid": None if unbound else secid,
        })

    # ------------------------------------------------------------------ internals

    def _retrieve(self, question: str, market: str, secid: str, user_id: Any) -> list[dict[str, Any]]:
        if self._retriever is None:
            return []
        try:
            hits = self._retriever.search(question, market, secid, top_k=self._top_k,
                                          user_id=_as_int(user_id))
        except Exception:
            return []
        return list(hits or [])

    async def _quote(self, market: str, secid: str, provided: Any) -> dict[str, Any]:
        if isinstance(provided, dict) and provided:
            return dict(provided)
        if self._quote_provider is None:
            return {}
        try:
            snapshot = await self._quote_provider(market, secid)
        except Exception:
            return {}
        return dict(snapshot or {})

    async def _fundamentals(self, market: str, secid: str, stock_name: str) -> dict[str, Any] | None:
        if self._fundamental_provider is None:
            return None
        try:
            snapshot = await asyncio.wait_for(
                self._fundamental_provider.fetch(market, secid, limit=3),
                timeout=3.0,
            )
        except Exception:
            return None
        rows = [row for row in (snapshot or {}).get("items") or [] if isinstance(row, dict)]
        if not rows:
            return None
        fields = (
            ("revenue", "营收"),
            ("netProfit", "归母净利"),
            ("roe", "ROE(%)"),
            ("eps", "EPS"),
            ("bvps", "每股净资产"),
            ("revenueYoy", "营收同比(%)"),
            ("profitYoy", "净利同比(%)"),
        )
        period_lines: list[str] = []
        for row in rows[:3]:
            row_currency = row.get("currency") or (snapshot or {}).get("currency") or ""
            metrics = "，".join(
                f"{label}={row[key]}" for key, label in fields if row.get(key) not in (None, "")
            )
            if metrics:
                period_lines.append(
                    f"{row.get('reportDate')}({row.get('reportType')}, {row_currency})：{metrics}"
                )
        if not period_lines:
            return None
        latest_date = str(rows[0].get("reportDate") or "latest")
        uid = f"fund:{market}:{secid}:{latest_date}"
        summary_text = "；".join(period_lines)
        return {
            "line": f"[{uid}] {summary_text}",
            "citation": {
                "chunkUid": uid,
                "title": f"{stock_name or secid} 财报快照（最新 {latest_date}）",
                "sourceUrl": None,
                "score": None,
                "snippet": summary_text[:400],
            },
        }

    def _messages(self, request: dict[str, Any], market: str, secid: str, question: str,
                  hits: list[dict[str, Any]], quote: dict[str, Any],
                  *, unbound: bool = False, fundamentals_line: str | None = None) -> list[dict[str, Any]]:
        messages: list[dict[str, Any]] = [{"role": "system", "content": SYSTEM_PROMPT}]
        history = request.get("history") or []
        if isinstance(history, list):
            for item in history[-MAX_HISTORY_MESSAGES:]:
                if not isinstance(item, dict):
                    continue
                role = str(item.get("role") or "").lower()
                content = str(item.get("content") or "").strip()
                if role in ("user", "assistant") and content:
                    messages.append({"role": role, "content": content})

        if unbound:
            context_lines = [
                "模式：自由理念问答（未绑定单一公司上下文，聚焦价值投资原则、商业模式与风险框架讨论；"
                "严禁编造具体公司财报数字，严禁给出任何具体买入价、卖出价、目标价或分档建议）"
            ]
        else:
            context_lines = [f"标的：{request.get('stock_name') or '—'}（{market} {secid}）"]
            if quote:
                context_lines.append(
                    "只读行情快照：" + ", ".join(
                        f"{key}={quote.get(key)}"
                        for key in ("last", "changePct", "pe", "pb", "dividendYield", "asOf", "source")
                        if quote.get(key) is not None
                    )
                )
            else:
                context_lines.append("只读行情快照：缺失（不得编造价格）")
            if fundamentals_line:
                context_lines.append(f"已披露财报快照（只读事实，引用请用方括号内ID）：\n- {fundamentals_line}")
            if hits:
                context_lines.append("检索到的证据（仅限该 market+secid）：")
                for hit in hits[: self._top_k]:
                    context_lines.append(
                        f"- [{hit.get('chunk_uid') or hit.get('chunkUid') or 'unknown'}] "
                        f"{_snippet(hit)}"
                    )
            elif not fundamentals_line:
                context_lines.append("检索到的证据：无。请明确说明现有证据不足以支撑结论。")

        messages.append({"role": "user", "content": "\n".join(context_lines) + f"\n\n问题：{question}"})
        return messages


def _event(name: str, data: dict[str, Any]) -> dict[str, Any]:
    return {"event": name, "data": data}


def _citation(hit: dict[str, Any]) -> dict[str, Any]:
    return {
        "chunkUid": hit.get("chunk_uid") or hit.get("chunkUid"),
        "title": hit.get("title") or hit.get("doc_title"),
        "sourceUrl": hit.get("source_url") or hit.get("sourceUrl"),
        "score": hit.get("score"),
        "snippet": _snippet(hit),
    }


def _snippet(hit: dict[str, Any]) -> str:
    text = str(hit.get("content") or hit.get("text") or "").strip()
    return text[:400]


def _usage(usage: dict[str, Any]) -> dict[str, int]:
    prompt_tokens = int(usage.get("prompt_tokens", usage.get("input_tokens", 0)) or 0)
    completion_tokens = int(usage.get("completion_tokens", usage.get("output_tokens", 0)) or 0)
    return {"promptTokens": prompt_tokens, "completionTokens": completion_tokens}


def _as_int(value: Any) -> int | None:
    try:
        return int(value)
    except (TypeError, ValueError):
        return None
