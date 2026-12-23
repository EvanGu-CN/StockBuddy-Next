"""Read-only Streamable HTTP MCP Server for StockBuddy-Next financial evidence tools.

Security guarantees:
* Fail-closed Bearer token auth (``503`` if ``MCP_SERVER_TOKEN`` is empty, ``401`` on mismatch);
* Exposes ONLY four read-only tools (``rag_search``, ``financial_snapshot``, ``quote_snapshot``,
  ``decimal_calculate``) — never exposes watchlist writes, ladder mutations, or price targets;
* Strict A/H entity separation via ``validate_scope(market, secid)``;
* ``rag_search`` is locked to ``user_id=None`` (public disclosures/documents only).
"""
from __future__ import annotations

import hmac
import json
import uuid
from typing import Any

from agent.bounded_workspace import decimal_calculate
from core.config import settings
from evidence.providers import (
    FundamentalEvidenceProvider,
    QuoteEvidenceProvider,
    RagEvidenceProvider,
)
from mcp.protocol import (
    INTERNAL_ERROR,
    INVALID_PARAMS,
    INVALID_REQUEST,
    MCP_PROTOCOL_VERSION,
    METHOD_NOT_FOUND,
    SERVER_NAME,
    SERVER_VERSION,
    SUPPORTED_PROTOCOL_VERSIONS,
    jsonrpc_error,
    jsonrpc_result,
    tool_text_result,
)
from rag.hybrid_retriever import validate_scope

_MAX_SESSIONS = 256
_READ_ONLY_ANNOTATIONS = {
    "readOnlyHint": True,
    "destructiveHint": False,
    "idempotentHint": True,
    "openWorldHint": False,
}

_TOOL_CATALOG: tuple[dict[str, Any], ...] = (
    {
        "name": "rag_search",
        "description": "检索指定 A/H 股标的的公开财报与公告文档切片（只读、严禁跨用户访问私有文档）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "market": {"type": "string", "enum": ["A_SHARE", "HK_STOCK"]},
                "secid": {"type": "string", "description": "A 股如 0.000001/1.600519，港股如 116.00700"},
                "query": {"type": "string", "description": "检索关键词"},
                "top_k": {"type": "integer", "minimum": 1, "maximum": 6, "default": 4},
            },
            "required": ["market", "secid", "query"],
        },
        "annotations": _READ_ONLY_ANNOTATIONS,
    },
    {
        "name": "financial_snapshot",
        "description": "读取指定 A/H 股标的的多期已披露财报快照（营收、归母净利、ROE、EPS 等，只读）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "market": {"type": "string", "enum": ["A_SHARE", "HK_STOCK"]},
                "secid": {"type": "string", "description": "A 股如 0.000001/1.600519，港股如 116.00700"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 8, "default": 6},
            },
            "required": ["market", "secid"],
        },
        "annotations": _READ_ONLY_ANNOTATIONS,
    },
    {
        "name": "quote_snapshot",
        "description": "读取指定 A/H 股标的的只读实时行情与估值倍数快照（现价、PE、PB、股息率等）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "market": {"type": "string", "enum": ["A_SHARE", "HK_STOCK"]},
                "secid": {"type": "string", "description": "A 股如 0.000001/1.600519，港股如 116.00700"},
            },
            "required": ["market", "secid"],
        },
        "annotations": _READ_ONLY_ANNOTATIONS,
    },
    {
        "name": "decimal_calculate",
        "description": "基于 Decimal 精确计算加减乘除与括号表达式（小数请用字符串字面量如 ('125.4' - '100') / '100'，禁止 bare float 与任意代码执行）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "expression": {"type": "string", "description": "例如 ('125.4' - '100') / '100' 或 (125 - 100) / 100"},
            },
            "required": ["expression"],
        },
        "annotations": _READ_ONLY_ANNOTATIONS,
    },
)


class McpAuthError(RuntimeError):
    """Raised when MCP Bearer token verification fails."""

    def __init__(self, status_code: int, message: str) -> None:
        super().__init__(message)
        self.status_code = int(status_code)


def _format_evidence_items(items: list[Any]) -> tuple[str, dict[str, Any]]:
    serialized = [
        {
            "chunk_uid": item.chunk_uid,
            "source_type": item.source_type,
            "trust_level": item.trust_level,
            "title": item.title,
            "as_of": item.as_of,
            "url": item.url,
            "content": item.content,
        }
        for item in items
    ]
    if not serialized:
        return "未找到匹配数据。", {"count": 0, "items": []}
    lines = [
        f"[{entry['chunk_uid']}] {entry['title']} ({entry['as_of'] or '日期未知'}): {entry['content']}"
        for entry in serialized
    ]
    return "\n\n".join(lines), {"count": len(serialized), "items": serialized}


def _extract_scope(args: dict[str, Any]) -> tuple[str, str]:
    market = str(args.get("market") or "").strip().upper()
    secid = str(args.get("secid") or "").strip()
    validate_scope(market, secid)
    return market, secid


class ReadOnlyMcpServer:
    """In-process MCP Streamable HTTP server implementing the 2025-03-26 JSON-RPC contract."""

    def __init__(
        self,
        *,
        retriever: Any = None,
        fundamental_provider: Any = None,
        quote_provider: Any = None,
        token: str | None = None,
    ) -> None:
        self._retriever = retriever
        self._fundamental = fundamental_provider
        self._quote = quote_provider
        self._token_override = token
        self._sessions: set[str] = set()

    def _effective_token(self) -> str:
        if self._token_override is not None:
            return self._token_override.strip()
        return str(settings.mcp_server_token or "").strip()

    def verify_bearer(self, auth_header: str | None) -> None:
        expected = self._effective_token()
        if not expected:
            raise McpAuthError(503, "MCP server is disabled (MCP_SERVER_TOKEN not configured)")
        raw = str(auth_header or "").strip()
        if not raw.lower().startswith("bearer "):
            raise McpAuthError(401, "invalid or missing bearer token")
        provided = raw[7:].strip()
        if not provided or not hmac.compare_digest(provided, expected):
            raise McpAuthError(401, "invalid or missing bearer token")

    def terminate_session(self, session_id: str | None) -> None:
        if session_id:
            self._sessions.discard(session_id)

    def _register_session(self) -> str:
        sid = uuid.uuid4().hex
        if len(self._sessions) >= _MAX_SESSIONS:
            self._sessions.pop()
        self._sessions.add(sid)
        return sid

    async def handle_jsonrpc(
        self,
        payload: Any,
        *,
        session_id: str | None = None,
    ) -> tuple[int, dict[str, Any] | None, dict[str, str]]:
        if not isinstance(payload, dict):
            return 400, jsonrpc_error(None, INVALID_REQUEST, "JSON-RPC payload must be an object"), {}
        if payload.get("jsonrpc") != "2.0" or not isinstance(payload.get("method"), str):
            return 400, jsonrpc_error(payload.get("id"), INVALID_REQUEST, "invalid JSON-RPC 2.0 request"), {}

        method = payload["method"]
        params = payload.get("params") if isinstance(payload.get("params"), dict) else {}
        has_id = "id" in payload
        req_id = payload.get("id")

        if method == "initialize":
            requested = str(params.get("protocolVersion") or "").strip()
            negotiated = requested if requested in SUPPORTED_PROTOCOL_VERSIONS else MCP_PROTOCOL_VERSION
            new_session_id = session_id if session_id in self._sessions else self._register_session()
            result = {
                "protocolVersion": negotiated,
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
                "instructions": "只读 A/H 股金融证据工具；严禁请求或推断买卖价格档位。",
            }
            return 200, jsonrpc_result(req_id, result), {"Mcp-Session-Id": new_session_id}

        if method == "notifications/initialized" or not has_id:
            return 202, None, {}

        if method == "ping":
            return 200, jsonrpc_result(req_id, {}), {}

        if method == "tools/list":
            return 200, jsonrpc_result(req_id, {"tools": list(_TOOL_CATALOG)}), {}

        if method == "tools/call":
            name = str(params.get("name") or "").strip()
            args = params.get("arguments")
            if args is None:
                args = {}
            if not isinstance(args, dict):
                return 200, jsonrpc_error(req_id, INVALID_PARAMS, "tool arguments must be an object"), {}
            try:
                tool_result = await self._call_tool(name, args)
            except ValueError as exc:
                tool_result = tool_text_result(str(exc), is_error=True)
            except Exception as exc:  # noqa: BLE001 - isolate tool failure inside MCP result
                return 200, jsonrpc_error(req_id, INTERNAL_ERROR, f"tool error: {type(exc).__name__}"), {}
            return 200, jsonrpc_result(req_id, tool_result), {}

        return 200, jsonrpc_error(req_id, METHOD_NOT_FOUND, f"method not found: {method}"), {}

    async def _call_tool(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        if name == "rag_search":
            market, secid = _extract_scope(args)
            query = " ".join(str(args.get("query") or "").split())
            if not query:
                raise ValueError("query 不能为空")
            try:
                top_k = max(1, min(int(args.get("top_k", 4)), 6))
            except (TypeError, ValueError):
                top_k = 4
            if self._retriever is None:
                raise ValueError("RAG 检索器暂不可用")
            provider = RagEvidenceProvider(self._retriever, top_k=top_k)
            # Lock user_id=None so external MCP callers can only read public documents.
            outcome = await provider.search({"market": market, "secid": secid, "userId": None}, query, top_k=top_k)
            text, structured = _format_evidence_items(list(outcome.items))
            return tool_text_result(text, structured=structured)

        if name == "financial_snapshot":
            market, secid = _extract_scope(args)
            try:
                limit = max(1, min(int(args.get("limit", 6)), 8))
            except (TypeError, ValueError):
                limit = 6
            if self._fundamental is None:
                raise ValueError("财报快照数据源暂不可用")
            provider = FundamentalEvidenceProvider(self._fundamental, limit=limit)
            outcome = await provider.gather({"market": market, "secid": secid})
            text, structured = _format_evidence_items(list(outcome.items))
            return tool_text_result(text, structured=structured)

        if name == "quote_snapshot":
            market, secid = _extract_scope(args)
            if self._quote is None:
                raise ValueError("行情快照数据源暂不可用")
            provider = QuoteEvidenceProvider(self._quote)
            outcome = await provider.gather({"market": market, "secid": secid})
            text, structured = _format_evidence_items(list(outcome.items))
            return tool_text_result(text, structured=structured)

        if name == "decimal_calculate":
            expression = str(args.get("expression") or "").strip()
            value = decimal_calculate(expression)
            return tool_text_result(
                json.dumps({"expression": expression, "result": value}, ensure_ascii=False),
                structured={"expression": expression, "result": value},
            )

        raise ValueError(f"未知或未授权的只读工具: {name or '(empty)'}")
