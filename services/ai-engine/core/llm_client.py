"""OpenAI-compatible LLM client with real usage token accounting."""
from __future__ import annotations

import json
import time
from dataclasses import dataclass, field
from typing import Any

import httpx

from core.config import settings


class LLMError(RuntimeError):
    """Raised when the upstream LLM call fails."""

    def __init__(self, message: str, *, status_code: int | None = None,
                 retryable: bool = False) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.retryable = retryable


def _is_retryable_status(status_code: int) -> bool:
    return status_code in (408, 429) or status_code >= 500


@dataclass
class LLMResponse:
    content: str
    prompt_tokens: int = 0
    completion_tokens: int = 0
    model: str = ""
    usage: dict[str, Any] = field(default_factory=dict)
    finish_reason: str = ""
    # O-01: OpenAI-compatible function calling. The tool loop is the only consumer;
    # every other caller keeps ignoring this field.
    tool_calls: list[dict[str, Any]] = field(default_factory=list)


class LLMClient:
    def __init__(self, api_base: str | None = None, api_key: str | None = None,
                 model: str | None = None, timeout_seconds: float = 90.0,
                 transport: httpx.AsyncBaseTransport | None = None) -> None:
        self._api_base = (api_base or settings.llm_api_base).rstrip("/")
        self._api_key = api_key if api_key is not None else settings.llm_api_key
        self._model = model or settings.llm_model
        self._timeout = timeout_seconds
        self._transport = transport

    def _client(self, timeout: float) -> httpx.AsyncClient:
        return httpx.AsyncClient(timeout=timeout, transport=self._transport)

    async def chat(self, messages: list[dict[str, Any]], *, streaming: bool = False,
                   temperature: float = 0.2, web_search: bool = False,
                   thinking: bool = False, deadline_epoch_ms: int | None = None,
                   max_tokens: int | None = None,
                   disable_thinking: bool = False,
                   tools: list[dict[str, Any]] | None = None,
                   tool_choice: str | None = None) -> LLMResponse:
        if not self._api_key:
            raise LLMError("LLM API key is not configured", retryable=False)

        timeout = self._timeout
        if deadline_epoch_ms is not None:
            remaining = max(1.0, (deadline_epoch_ms - int(time.time() * 1000)) / 1000)
            timeout = min(timeout, remaining)

        payload = self._payload(messages, streaming=streaming, temperature=temperature,
                                web_search=web_search, thinking=thinking, max_tokens=max_tokens,
                                disable_thinking=disable_thinking, tools=tools,
                                tool_choice=tool_choice)
        headers = {"Authorization": f"Bearer {self._api_key}", "Content-Type": "application/json"}
        url = f"{self._api_base}/chat/completions"
        try:
            if streaming:
                return await self._stream(url, payload, headers, timeout)
            return await self._non_stream(url, payload, headers, timeout)
        except httpx.HTTPError as exc:
            raise LLMError(f"llm http error: {exc}", retryable=True) from exc

    def _payload(self, messages: list[dict[str, Any]], *, streaming: bool, temperature: float,
                 web_search: bool, thinking: bool,
                 max_tokens: int | None = None,
                 disable_thinking: bool = False,
                 tools: list[dict[str, Any]] | None = None,
                 tool_choice: str | None = None) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "model": self._model,
            "messages": messages,
            "stream": streaming,
            "temperature": temperature,
        }
        if tools:
            # O-01: 只传白名单工具的 JSON Schema，模型只能决定调用哪一个，不能改工具实现
            payload["tools"] = tools
            payload["tool_choice"] = tool_choice or "auto"
        if max_tokens is not None and int(max_tokens) > 0:
            # 可配置输出上限；传 None 或 <= 0 时省略该字段，使用模型自身上限
            payload["max_tokens"] = int(max_tokens)
        if streaming:
            payload["stream_options"] = {"include_usage": True}
        if web_search:
            payload["web_search"] = True
        if thinking:
            payload["thinking"] = {"type": "enabled"}
        elif disable_thinking:
            # 部分模型（如 volces 上的 deepseek-v4.1-flash）默认开启思考，必须显式关闭，
            # 否则 reasoning token 会吃掉 max_tokens 预算并把正文挤成空串
            payload["thinking"] = {"type": "disabled"}
        return payload

    async def stream_events(self, messages: list[dict[str, Any]], *, temperature: float = 0.2,
                            web_search: bool = False, thinking: bool = False,
                            disable_thinking: bool = False,
                            max_tokens: int | None = None,
                            deadline_epoch_ms: int | None = None):
        """Token-level stream for the interactive SSE channel.

        Yields ``{"type": "delta", "content": str}`` for every token chunk and exactly one
        final ``{"type": "usage", "usage": {...}, "model": str}`` carrying the real usage
        reported by the provider. The caller is responsible for persisting the assembled
        answer only after the usage event arrives.
        """
        if not self._api_key:
            raise LLMError("LLM API key is not configured", retryable=False)

        timeout = self._timeout
        if deadline_epoch_ms is not None:
            remaining = max(1.0, (deadline_epoch_ms - int(time.time() * 1000)) / 1000)
            timeout = min(timeout, remaining)

        payload = self._payload(messages, streaming=True, temperature=temperature,
                                web_search=web_search, thinking=thinking,
                                max_tokens=max_tokens,
                                disable_thinking=disable_thinking)
        headers = {"Authorization": f"Bearer {self._api_key}", "Content-Type": "application/json"}
        url = f"{self._api_base}/chat/completions"
        usage: dict[str, Any] = {}
        model = payload.get("model", "")
        try:
            async with self._client(timeout) as client:
                async with client.stream("POST", url, json=payload, headers=headers) as response:
                    if response.status_code >= 400:
                        body = (await response.aread()).decode("utf-8", errors="ignore")
                        code = response.status_code
                        raise LLMError(f"llm status {code}: {body[:200]}",
                                       status_code=code,
                                       retryable=_is_retryable_status(code))
                    async for line in response.aiter_lines():
                        if not line or not line.startswith("data:"):
                            continue
                        data = line[5:].strip()
                        if data == "[DONE]":
                            break
                        try:
                            chunk = json.loads(data)
                        except json.JSONDecodeError:
                            continue
                        model = chunk.get("model") or model
                        if chunk.get("usage"):
                            usage = chunk["usage"]
                        for choice in chunk.get("choices") or []:
                            delta = choice.get("delta") or {}
                            if delta.get("content"):
                                yield {"type": "delta", "content": delta["content"]}
        except httpx.HTTPError as exc:
            raise LLMError(f"llm http error: {exc}", retryable=True) from exc
        yield {"type": "usage", "usage": usage, "model": model}

    async def _non_stream(self, url: str, payload: dict[str, Any], headers: dict[str, str],
                          timeout: float) -> LLMResponse:
        async with self._client(timeout) as client:
            response = await client.post(url, json=payload, headers=headers)
            if response.status_code >= 400:
                code = response.status_code
                raise LLMError(f"llm status {code}: {response.text[:200]}",
                               status_code=code,
                               retryable=_is_retryable_status(code))
            data = response.json()
        choices = data.get("choices") or []
        if not choices:
            raise LLMError("llm returned no choices", retryable=True)
        message = choices[0].get("message") or {}
        content = message.get("content") or ""
        response = self._build_response(content, data)
        response.tool_calls = [call for call in (message.get("tool_calls") or [])
                               if isinstance(call, dict)]
        return response

    async def _stream(self, url: str, payload: dict[str, Any], headers: dict[str, str],
                      timeout: float) -> LLMResponse:
        parts: list[str] = []
        usage: dict[str, Any] = {}
        model = payload.get("model", "")
        async with self._client(timeout) as client:
            async with client.stream("POST", url, json=payload, headers=headers) as response:
                if response.status_code >= 400:
                    body = (await response.aread()).decode("utf-8", errors="ignore")
                    code = response.status_code
                    raise LLMError(f"llm status {code}: {body[:200]}",
                                   status_code=code,
                                   retryable=_is_retryable_status(code))
                async for line in response.aiter_lines():
                    if not line or not line.startswith("data:"):
                        continue
                    data = line[5:].strip()
                    if data == "[DONE]":
                        break
                    try:
                        chunk = json.loads(data)
                    except json.JSONDecodeError:
                        continue
                    model = chunk.get("model") or model
                    if chunk.get("usage"):
                        usage = chunk["usage"]
                    for choice in chunk.get("choices") or []:
                        delta = choice.get("delta") or {}
                        if delta.get("content"):
                            parts.append(delta["content"])
        return self._build_response("".join(parts), {"usage": usage, "model": model})

    def _build_response(self, content: str, data: dict[str, Any]) -> LLMResponse:
        usage = data.get("usage") or {}
        prompt_tokens = int(usage.get("prompt_tokens", usage.get("input_tokens", 0)) or 0)
        completion_tokens = int(usage.get("completion_tokens", usage.get("output_tokens", 0)) or 0)
        choices = data.get("choices") or []
        finish_reason = str((choices[0] or {}).get("finish_reason") or "") if choices else ""
        return LLMResponse(
            content=content or "",
            prompt_tokens=prompt_tokens,
            completion_tokens=completion_tokens,
            model=data.get("model", self._model),
            usage=usage,
            finish_reason=finish_reason,
        )
