"""Controlled Streamable HTTP MCP Client & EvidenceToolbox adapter.

Enterprise guardrails enforced here:
* Whitelist filtering on remote ``tools/list`` (fail-closed if allow-list is empty);
* Parameter pinning: ``market`` / ``secid`` / ``stock_code`` / ``user_id`` are stripped
  from the OpenAI schema exposed to the LLM and injected server-side from ``task``;
* Untrusted output normalization: remote MCP results pass through ``sanitize_external_text``
  + ``detect_injection``, are truncated to ``max_chars``, and are tagged
  ``source_type="MCP_EXTERNAL"`` / ``trust_level="EXTERNAL"`` so ``EvidenceBundle`` wraps
  them inside ``[UNTRUSTED_WEB_DATA]`` boundaries.
"""
from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone
from typing import Any, Sequence

import httpx

from evidence.bundle import TRUST_EXTERNAL, EvidenceItem, stable_uid
from evidence.guard import detect_injection, sanitize_external_text
from mcp.protocol import MCP_PROTOCOL_VERSION

SHANGHAI = timezone(timedelta(hours=8))

PINNED_SCOPE_PARAMS = frozenset({
    "market",
    "secid",
    "stock_code",
    "symbol",
    "code",
    "user_id",
    "owner_user_id",
})


class McpClientError(RuntimeError):
    """Raised when calling an external MCP server fails."""


class ControlledMcpClient:
    """Minimal Streamable HTTP JSON-RPC 2.0 client for MCP 2025-03-26."""

    def __init__(
        self,
        url: str,
        *,
        token: str = "",
        timeout_seconds: float = 8.0,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        self._url = str(url or "").strip()
        self._token = str(token or "").strip()
        self._timeout = max(1.0, float(timeout_seconds))
        self._transport = transport
        self._session_id: str | None = None
        self._next_id = 0

    def _headers(self) -> dict[str, str]:
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
            "MCP-Protocol-Version": MCP_PROTOCOL_VERSION,
        }
        if self._token:
            headers["Authorization"] = f"Bearer {self._token}"
        if self._session_id:
            headers["Mcp-Session-Id"] = self._session_id
        return headers

    def _req_id(self) -> int:
        self._next_id += 1
        return self._next_id

    @staticmethod
    def _parse_response_payload(response: httpx.Response) -> dict[str, Any]:
        content_type = (response.headers.get("content-type") or "").lower()
        if "text/event-stream" in content_type:
            for line in response.text.splitlines():
                stripped = line.strip()
                if not stripped.startswith("data:"):
                    continue
                raw = stripped[5:].strip()
                if not raw or raw == "[DONE]":
                    continue
                try:
                    data = json.loads(raw)
                except json.JSONDecodeError:
                    continue
                if isinstance(data, dict) and ("result" in data or "error" in data):
                    return data
            raise McpClientError("empty or invalid SSE JSON-RPC response")
        try:
            data = response.json()
        except ValueError as exc:
            raise McpClientError("invalid JSON response from MCP server") from exc
        if not isinstance(data, dict):
            raise McpClientError("MCP response must be a JSON object")
        return data

    async def _post(self, payload: dict[str, Any], *, expect_body: bool = True) -> dict[str, Any] | None:
        if not self._url:
            raise McpClientError("MCP client URL is not configured")
        try:
            async with httpx.AsyncClient(timeout=self._timeout, transport=self._transport) as client:
                response = await client.post(self._url, json=payload, headers=self._headers())
        except httpx.HTTPError as exc:
            raise McpClientError(f"mcp http error: {exc}") from exc

        sid = response.headers.get("mcp-session-id") or response.headers.get("Mcp-Session-Id")
        if sid:
            self._session_id = sid.strip()

        if response.status_code >= 400:
            raise McpClientError(f"mcp status {response.status_code}: {response.text[:160]}")
        if not expect_body or response.status_code in (202, 204):
            return None

        data = self._parse_response_payload(response)
        if "error" in data and data["error"] is not None:
            err = data["error"]
            msg = err.get("message") if isinstance(err, dict) else str(err)
            raise McpClientError(f"mcp rpc error: {msg}")
        return data

    async def initialize(self) -> dict[str, Any]:
        req = {
            "jsonrpc": "2.0",
            "id": self._req_id(),
            "method": "initialize",
            "params": {
                "protocolVersion": MCP_PROTOCOL_VERSION,
                "capabilities": {},
                "clientInfo": {"name": "stockbuddy-ai-engine", "version": "2.0.0"},
            },
        }
        data = await self._post(req)
        await self._post({"jsonrpc": "2.0", "method": "notifications/initialized"}, expect_body=False)
        return dict((data or {}).get("result") or {})

    async def list_tools(self) -> list[dict[str, Any]]:
        if not self._session_id:
            await self.initialize()
        req = {"jsonrpc": "2.0", "id": self._req_id(), "method": "tools/list", "params": {}}
        data = await self._post(req)
        result = (data or {}).get("result") or {}
        tools = result.get("tools") or []
        return [item for item in tools if isinstance(item, dict)]

    async def call_tool(self, name: str, arguments: dict[str, Any]) -> dict[str, Any]:
        if not self._session_id:
            await self.initialize()
        req = {
            "jsonrpc": "2.0",
            "id": self._req_id(),
            "method": "tools/call",
            "params": {"name": name, "arguments": arguments},
        }
        data = await self._post(req)
        return dict((data or {}).get("result") or {})


def _sanitize_tool_schema(raw_schema: Any) -> dict[str, Any]:
    """Strip scope-pinning parameters so the LLM cannot target arbitrary stocks or users."""
    if not isinstance(raw_schema, dict):
        return {"type": "object", "properties": {}}
    raw_props = raw_schema.get("properties") if isinstance(raw_schema.get("properties"), dict) else {}
    safe_props = {
        key: val for key, val in raw_props.items()
        if str(key).lower() not in PINNED_SCOPE_PARAMS
    }
    raw_required = raw_schema.get("required") if isinstance(raw_schema.get("required"), list) else []
    safe_required = [
        key for key in raw_required
        if str(key).lower() not in PINNED_SCOPE_PARAMS and key in safe_props
    ]
    schema: dict[str, Any] = {"type": "object", "properties": safe_props}
    if safe_required:
        schema["required"] = safe_required
    return schema


def _extract_mcp_text(result: dict[str, Any]) -> str:
    parts: list[str] = []
    for entry in result.get("content") or []:
        if isinstance(entry, dict) and entry.get("type") == "text":
            text = str(entry.get("text") or "").strip()
            if text:
                parts.append(text)
    if not parts and isinstance(result.get("structuredContent"), dict):
        parts.append(json.dumps(result["structuredContent"], ensure_ascii=False))
    return "\n".join(parts).strip()


class McpToolAdapter:
    """Wraps a ``ControlledMcpClient`` with allow-list, parameter pinning, and sanitization."""

    def __init__(
        self,
        client: ControlledMcpClient,
        *,
        allowed_tools: Sequence[str] = (),
        max_chars: int = 2000,
        prefix: str = "mcp__",
    ) -> None:
        self._client = client
        self._allowed = {
            str(name or "").strip().lower()
            for name in allowed_tools
            if str(name or "").strip()
        }
        self._max_chars = max(200, int(max_chars))
        self._prefix = prefix
        self._specs: list[dict[str, Any]] = []
        self._remote_props: dict[str, set[str]] = {}
        self._remote_names: dict[str, str] = {}

    def _strip_prefix(self, exposed_name: str) -> str:
        raw = str(exposed_name or "").strip()
        if raw.startswith(self._prefix):
            return raw[len(self._prefix):]
        return raw

    async def refresh_tools(self) -> list[dict[str, Any]]:
        if not self._allowed:
            self._specs = []
            self._remote_props = {}
            self._remote_names = {}
            return []
        remote_tools = await self._client.list_tools()
        specs: list[dict[str, Any]] = []
        props_map: dict[str, set[str]] = {}
        names_map: dict[str, str] = {}
        for tool in remote_tools:
            remote_name = str(tool.get("name") or "").strip()
            lowered = remote_name.lower()
            if not remote_name or lowered not in self._allowed:
                continue
            raw_schema = tool.get("inputSchema") if isinstance(tool.get("inputSchema"), dict) else {}
            raw_props = raw_schema.get("properties") if isinstance(raw_schema.get("properties"), dict) else {}
            props_map[lowered] = {str(k) for k in raw_props}
            names_map[lowered] = remote_name
            specs.append({
                "type": "function",
                "function": {
                    "name": f"{self._prefix}{remote_name}",
                    "description": str(tool.get("description") or f"外部 MCP 只读工具 {remote_name}")[:300],
                    "parameters": _sanitize_tool_schema(raw_schema),
                },
            })
        self._specs = specs
        self._remote_props = props_map
        self._remote_names = names_map
        return list(self._specs)

    def tool_specs(self) -> list[dict[str, Any]]:
        return list(self._specs)

    async def call_tool(
        self,
        exposed_name: str,
        task: dict[str, Any],
        args: dict[str, Any],
    ) -> tuple[list[EvidenceItem], dict[str, Any]]:
        from evidence.tools import ToolBlockedError

        requested = self._strip_prefix(exposed_name)
        lowered = requested.lower()
        if not lowered or lowered not in self._allowed:
            raise ToolBlockedError(f"mcp tool not allowed: {requested or '(empty)'}")

        remote_name = self._remote_names.get(lowered, requested)
        safe_args: dict[str, Any] = {
            k: v for k, v in (args or {}).items()
            if str(k).lower() not in PINNED_SCOPE_PARAMS
        }

        declared = self._remote_props.get(lowered, set())
        market = str(task.get("market") or "").strip().upper()
        secid = str(task.get("secid") or "").strip()
        if "market" in declared and market:
            safe_args["market"] = market
        if "secid" in declared and secid:
            safe_args["secid"] = secid

        result = await self._client.call_tool(remote_name, safe_args)
        if result.get("isError"):
            err_text = _extract_mcp_text(result) or "remote MCP tool returned error"
            raise McpClientError(err_text[:200])

        raw_text = _extract_mcp_text(result)
        if not raw_text:
            raise McpClientError("remote MCP tool returned empty content")

        injection_hits = detect_injection(raw_text)
        cleaned = sanitize_external_text(raw_text)[: self._max_chars]
        if not cleaned:
            raise McpClientError("remote MCP tool content empty after sanitization")

        item = EvidenceItem(
            chunk_uid=stable_uid("mcp", remote_name, market, secid, cleaned[:120]),
            source_type="MCP_EXTERNAL",
            trust_level=TRUST_EXTERNAL,
            title=f"MCP:{remote_name}",
            content=cleaned,
            market=market,
            secid=secid,
            as_of=datetime.now(tz=SHANGHAI).date().isoformat(),
        )
        detail = {
            "hits": 1,
            "mcpTool": remote_name,
            "chars": len(cleaned),
            "injectionHits": injection_hits,
        }
        return [item], detail
