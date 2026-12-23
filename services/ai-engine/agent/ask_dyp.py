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
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
import re
from typing import Any, AsyncIterator, Awaitable, Callable

from agent.ask_context import (
    MAX_HISTORY_MESSAGES,
    QueryRewriteResult,
    classify_ask_intent,
    compress_history,
    normalize_history,
    rewrite_retrieval_query,
)
from core.llm_client import LLMError
from core.llm_provider import ByokProfileError, ResolvedLLM, make_task_resolver
from core.llm_router import bind_llm_route
from core.number_format import currency_label, format_amount_in_yi, period_label
from rag.hybrid_retriever import validate_scope

PROMPT_VERSION = "ask-dyp-v1"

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
_ADVERSATIVE = re.compile(r"(?:但是|但|不过|然而|只是|可是)")
_PRICE_NEAR_TERM = re.compile(
    r"(?:__TIER__|买入价|卖出价|目标价|建仓价|加仓价|减仓价)[^。！？!\n；;，,]{0,16}?(\d+(?:\.\d+)?)"
    r"|(\d+(?:\.\d+)?)[^。！？!\n；;，,]{0,12}?(?:买入价|卖出价|目标价|建仓价|加仓价|减仓价|__TIER__)"
)
_REFUSAL_MARKER = re.compile(
    r"(不能|无法|不做|不会|严禁|从不|绝不|不给出|不提供|不推荐|不建议|不设|不讨论|拒绝|禁止|谈不上|不构成|无关|不是投资语言|不认领|不为.{0,8}背书|不背书|不认可|不采信|黑箱|不能证明|无法证明|无从证明|不能替代|无法替代|不代表|并不意味|并不能|无法判断|不能判断|不予评价|不作评价|不做评价)"
)
_RECOMMEND_MARKER = re.compile(
    r"(?<![不无未严禁绝从非勿别])(?:建议|推荐|可以考虑|可考虑|适合在?|不妨在?|参考(?:目标价|买入价|卖出价|建仓价|加仓价|减仓价|买\s*[1-5]\s*档|卖\s*[1-5]\s*档|价[位格]?|分档)|目标价(?:看|为|约|在(?!于)|可看|上看|下看|定在|设为)|(?:买入价|卖出价|建仓价|加仓价|减仓价)(?:为|约|在(?!于)|可设|定在|设为|看)|__TIER__(?:可设|定在|设为|为|约|在(?!于)|挂单|买入(?!价)|卖出(?!价)|加仓(?!价)|减仓(?!价)|建仓(?!价)|分批)|挂单|分批建仓|分批买入|分批卖出|止盈|止损|抄底)"
)
_NEGATED_RECOMMEND = re.compile(
    r"(?:不能|无法|不会|不|严禁|绝不|从不|无从|无需|不必)(?:给出|提供|作出|做出|做|给)?[^。！？!\n；;，,]{0,6}(?:建议|推荐|加仓建议|减仓建议|建仓建议|买入建议|卖出建议|分批建议|目标价|买入价|卖出价|止盈|止损|抄底)"
)
_QUOTE_ATTRIBUTION = re.compile(
    r"(?:你(?:提到|设定|给|说|问|设置|的)|您的?|系统(?:给出|算出|估值)|模型(?:给出|算出)|上述|所谓|质疑)"
)


def _extract_numbers(text: str) -> set[Decimal]:
    values: set[Decimal] = set()
    for raw in re.findall(r"\d+(?:\.\d+)?", text):
        try:
            values.add(Decimal(raw))
        except InvalidOperation:
            continue
    return values


def contains_forbidden_price_tier(answer: str, user_question: str | None = None) -> bool:
    """Block concrete buy/sell tiers or target prices while allowing policy refusals and user-premise rebuttals."""
    text = str(answer or "")
    if _SCHEMA_KEYS.search(text):
        return True
    question_numbers = _extract_numbers(user_question) if user_question else set()
    has_global_refusal = bool(_REFUSAL_MARKER.search(text))
    for sentence in re.split(r"[。！？!\n；;]+", text):
        if not _TIER_TERMS.search(sentence):
            continue
        for segment in _ADVERSATIVE.split(sentence):
            if not _TIER_TERMS.search(segment):
                continue
            # Neutralize tier-index digits ("买1档"/"卖2档") before checking for concrete price numbers.
            normalized = re.sub(r"[买卖]\s*[1-5]\s*档", "__TIER__", segment)
            check_recommend = _NEGATED_RECOMMEND.sub("", normalized)
            if _RECOMMEND_MARKER.search(check_recommend):
                return True
            matched_numbers: list[Decimal] = []
            for match in _PRICE_NEAR_TERM.finditer(normalized):
                raw_num = match.group(1) or match.group(2)
                if raw_num is not None:
                    try:
                        matched_numbers.append(Decimal(raw_num))
                    except InvalidOperation:
                        continue
            seg_refusal = bool(_REFUSAL_MARKER.search(segment))
            seg_quoted = bool(_QUOTE_ATTRIBUTION.search(segment))
            if matched_numbers:
                if seg_refusal:
                    continue
                if seg_quoted and question_numbers and all(n in question_numbers for n in matched_numbers):
                    continue
                return True
            if seg_refusal or seg_quoted or has_global_refusal:
                continue
            return True
    return False


class AskDypRunner:
    """Streams ``citation`` / ``delta`` / ``done`` / ``error`` events for one round."""

    def __init__(self, retriever: Any, llm_client: Any | None = None,
                 quote_provider: Callable[[str, str], Awaitable[dict[str, Any]]] | None = None,
                 top_k: int = 6,
                 llm_resolver: Callable[[dict[str, Any]], Awaitable[ResolvedLLM]] | None = None,
                 fundamental_provider: Any | None = None,
                 max_tokens: int | None = 4096,
                 enable_llm_context_ops: bool = True) -> None:
        self._retriever = retriever
        self._llm = llm_client
        self._quote_provider = quote_provider
        self._top_k = top_k
        self._llm_resolver = llm_resolver or make_task_resolver(llm_client)
        self._fundamental_provider = fundamental_provider
        self._max_tokens = (None if max_tokens is None or int(max_tokens) <= 0
                            else max(200, int(max_tokens)))
        self._enable_llm_context_ops = bool(enable_llm_context_ops)

    async def stream(self, request: dict[str, Any]) -> AsyncIterator[dict[str, Any]]:
        market = str(request.get("market") or "").strip()
        secid = str(request.get("secid") or "").strip()
        stock_name = str(request.get("stock_name") or "").strip()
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

        try:
            resolved = await self._llm_resolver(request)
        except ByokProfileError as exc:
            yield _event("error", {"code": exc.code, "message": str(exc)})
            return
        llm = resolved.client
        if llm is None:
            yield _event("error", {"code": "LLM_UNAVAILABLE", "message": "未配置可用的推理模型"})
            return

        history = normalize_history(request.get("history") or [])
        intent = classify_ask_intent(
            question,
            unbound=unbound,
            stock_name=stock_name,
            secid=secid,
        )
        aux_prompt_tokens = 0
        aux_completion_tokens = 0

        if intent.need_rag:
            rewrite_res = await rewrite_retrieval_query(
                question,
                history,
                stock_name=stock_name,
                llm=llm,
                enable_llm=self._enable_llm_context_ops,
                deadline_epoch_ms=request.get("deadline_epoch_ms"),
            )
            aux_prompt_tokens += int(rewrite_res.usage.get("prompt_tokens", 0) or 0)
            aux_completion_tokens += int(rewrite_res.usage.get("completion_tokens", 0) or 0)
            hits = self._retrieve(rewrite_res.query, market, secid, request.get("user_id"))
        else:
            rewrite_res = QueryRewriteResult(query=question, rewritten=False, method="none")
            hits = []

        fundamentals_item = (
            await self._fundamentals(market, secid, stock_name)
            if intent.need_fundamentals
            else None
        )
        citations = [_citation(hit) for hit in hits]
        if fundamentals_item is not None:
            citations.insert(0, fundamentals_item["citation"])
        for citation in citations:
            yield _event("citation", citation)

        quote = (
            await self._quote(market, secid, request.get("quote_snapshot"))
            if intent.need_quote
            else {}
        )
        quote_item = (
            self._quote_citation(market, secid, stock_name, quote)
            if intent.need_quote
            else None
        )
        if quote_item is not None:
            citations.insert(1 if fundamentals_item is not None else 0, quote_item["citation"])
            yield _event("citation", quote_item["citation"])

        compressed = await compress_history(
            history,
            llm=llm,
            stock_name=stock_name,
            enable_llm=self._enable_llm_context_ops,
            deadline_epoch_ms=request.get("deadline_epoch_ms"),
        )
        aux_prompt_tokens += int(compressed.usage.get("prompt_tokens", 0) or 0)
        aux_completion_tokens += int(compressed.usage.get("completion_tokens", 0) or 0)

        messages = self._messages(
            request, market, secid, question, hits, quote,
            unbound=unbound,
            intent_name=intent.intent,
            compressed_summary=compressed.summary,
            compressed_count=compressed.compressed_count,
            recent_history=compressed.recent,
            fundamentals_line=fundamentals_item["line"] if fundamentals_item else None,
            quote_line=quote_item["line"] if quote_item else None,
        )

        parts: list[str] = []
        usage: dict[str, Any] = {}
        model_name = ""
        try:
            async for item in bind_llm_route(llm, "fast").stream_events(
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
        if contains_forbidden_price_tier(answer, user_question=question):
            yield _event("error", {
                "code": "PRICE_TIER_BLOCKED",
                "message": "回答包含具体买卖档位/目标价，已按纪律拦截",
            })
            return

        final_usage = _usage(usage)
        final_usage["promptTokens"] += aux_prompt_tokens
        final_usage["completionTokens"] += aux_completion_tokens
        yield _event("done", {
            "content": answer,
            "citations": citations,
            "usage": final_usage,
            "modelName": model_name,
            "promptVersion": PROMPT_VERSION,
            "market": None if unbound else market,
            "secid": None if unbound else secid,
            "contextMeta": {
                "intent": intent.intent,
                "rewrittenQuery": rewrite_res.query if rewrite_res.rewritten else None,
                "rewriteMethod": rewrite_res.method,
                "historyTotal": compressed.total_count,
                "historyKept": len(compressed.recent),
                "historyCompressed": compressed.compressed_count,
                "summaryMethod": compressed.method,
            },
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
            ("roe", "ROE"),
            ("eps", "EPS"),
            ("bvps", "每股净资产"),
            ("revenueYoy", "营收同比"),
            ("profitYoy", "净利同比"),
        )
        yi_fields = frozenset({"revenue", "netProfit"})
        pct_fields = frozenset({"roe", "revenueYoy", "profitYoy"})

        def _fmt_metric(key: str, raw: Any) -> str:
            try:
                dec = Decimal(str(raw).strip())
            except (InvalidOperation, ValueError):
                return str(raw)
            if key in yi_fields:
                formatted = format_amount_in_yi(dec)
                return formatted if formatted is not None else str(raw)
            q = dec.quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
            return f"{q}%" if key in pct_fields else str(q)

        period_lines: list[str] = []
        for row in rows[:3]:
            row_currency = row.get("currency") or (snapshot or {}).get("currency") or ""
            metrics = "，".join(
                f"{label}={_fmt_metric(key, row[key])}" for key, label in fields if row.get(key) not in (None, "")
            )
            if metrics:
                period_lines.append(
                    f"{row.get('reportDate')}（{period_label(row.get('reportType'))}，{currency_label(row_currency)}）：{metrics}"
                )
        if not period_lines:
            return None
        latest_date = str(rows[0].get("reportDate") or "latest")
        uid = f"fund:{market}:{secid}:{latest_date}"
        summary_text = "；".join(period_lines)
        display_name = stock_name or _display_code(secid)
        return {
            "line": f"[{uid}] {summary_text}",
            "citation": {
                "chunkUid": uid,
                "title": f"{display_name} 财报快照（{latest_date}）",
                "sourceUrl": None,
                "score": None,
                "snippet": summary_text[:400],
            },
        }

    def _quote_citation(self, market: str, secid: str, stock_name: str, quote: dict[str, Any]) -> dict[str, Any] | None:
        if not quote:
            return None
        field_labels = (
            ("last", "现价"),
            ("changePct", "涨跌幅"),
            ("pe", "PE"),
            ("pb", "PB"),
            ("dividendYield", "股息率"),
            ("asOf", "时点"),
        )
        pct_keys = frozenset({"changePct", "dividendYield"})
        parts: list[str] = []
        for key, label in field_labels:
            val = quote.get(key)
            if val is None or val == "":
                continue
            if key in ("last", "changePct", "pe", "pb", "dividendYield"):
                try:
                    q = Decimal(str(val).strip()).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
                    parts.append(f"{label}={q}%" if key in pct_keys else f"{label}={q}")
                except (InvalidOperation, ValueError):
                    parts.append(f"{label}={val}")
            else:
                parts.append(f"{label}={str(val)[:19]}")
        if not parts:
            return None
        as_of = str(quote.get("asOf") or "latest")[:10]
        uid = f"quote:{market}:{secid}:{as_of}"
        text = "，".join(parts)
        return {
            "line": f"[{uid}] {text}",
            "citation": {
                "chunkUid": uid,
                "title": f"{stock_name or _display_code(secid)} 实时行情快照",
                "sourceUrl": None,
                "score": None,
                "snippet": text[:400],
            },
        }

    def _messages(self, request: dict[str, Any], market: str, secid: str, question: str,
                  hits: list[dict[str, Any]], quote: dict[str, Any],
                  *, unbound: bool = False, intent_name: str = "COMPANY_RESEARCH",
                  compressed_summary: str = "", compressed_count: int = 0,
                  recent_history: list[dict[str, str]] | None = None,
                  fundamentals_line: str | None = None,
                  quote_line: str | None = None) -> list[dict[str, Any]]:
        messages: list[dict[str, Any]] = [{"role": "system", "content": SYSTEM_PROMPT}]
        if compressed_summary:
            messages.append({
                "role": "system",
                "content": (
                    f"【更早对话滚动摘要（共压缩 {compressed_count} 条历史消息，"
                    "仅作上下文延续，不替代下方最新证据）】\n" + compressed_summary
                ),
            })
        if recent_history is not None:
            history_slice = recent_history
        else:
            history_slice = normalize_history(request.get("history") or [])[-MAX_HISTORY_MESSAGES:]
        for item in history_slice:
            messages.append({"role": item["role"], "content": item["content"]})

        if unbound:
            context_lines = [
                "模式：自由理念问答（未绑定单一公司上下文，聚焦价值投资原则、商业模式与风险框架讨论；"
                "严禁编造具体公司财报数字，严禁给出任何具体买入价、卖出价、目标价或分档建议）"
            ]
        elif intent_name == "CHITCHAT":
            context_lines = [
                f"当前会话标的：{request.get('stock_name') or '—'}（{market} {secid}）",
                "模式：日常寒暄/确认（无需引用财报或提示证据不足，请简短自然回应并引导继续讨论）",
            ]
        elif intent_name == "PHILOSOPHY_GENERAL":
            context_lines = [
                f"当前会话标的：{request.get('stock_name') or '—'}（{market} {secid}）",
                "模式：通用投资理念问答（聚焦价值投资原则讨论，无需硬套单公司数据或抱怨证据不足；"
                "严禁编造具体公司财报数字，严禁给出任何具体买入价、卖出价、目标价或分档建议）",
            ]
        else:
            context_lines = [f"标的：{request.get('stock_name') or '—'}（{market} {secid}）"]
            if quote_line:
                context_lines.append(f"只读行情快照（引用请用方括号内ID）：\n- {quote_line}")
            elif quote:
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


def _display_code(secid: Any) -> str:
    text = str(secid or "").strip()
    return text.split(".")[-1] if "." in text else text


def _citation(hit: dict[str, Any]) -> dict[str, Any]:
    raw_title = str(
        hit.get("document_title") or hit.get("title") or hit.get("doc_title")
        or hit.get("file_name") or ""
    ).strip()
    if raw_title in ("", "RAG 片段", "内部资料"):
        as_of = str(hit.get("as_of") or "").strip() or "日期未标注"
        page_no = hit.get("page_no")
        raw_title = (f"资料库文档（{as_of}，第 {page_no} 页）" if page_no is not None
                     else f"资料库文档（{as_of}）")
    return {
        "chunkUid": hit.get("chunk_uid") or hit.get("chunkUid"),
        "title": raw_title,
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
