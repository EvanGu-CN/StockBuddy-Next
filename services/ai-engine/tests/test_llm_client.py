import json

import httpx

from core.llm_client import LLMClient


async def test_non_streaming_call_parses_real_usage():
    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        assert body["stream"] is False
        return httpx.Response(200, json={
            "model": "deepseek-chat",
            "choices": [{"message": {"content": "hello"}}],
            "usage": {"prompt_tokens": 120, "completion_tokens": 80},
        })

    client = LLMClient(api_base="http://llm.test/v1", api_key="key", model="deepseek-chat",
                       transport=httpx.MockTransport(handler))
    response = await client.chat([{"role": "user", "content": "hi"}])

    assert response.content == "hello"
    assert response.prompt_tokens == 120
    assert response.completion_tokens == 80
    assert response.model == "deepseek-chat"


async def test_bounded_output_and_thinking_switch_are_sent_explicitly():
    captured: dict = {}

    def handler(request: httpx.Request) -> httpx.Response:
        captured.update(json.loads(request.content.decode("utf-8")))
        return httpx.Response(200, json={
            "model": "m",
            "choices": [{"message": {"content": "ok"}, "finish_reason": "stop"}],
            "usage": {"prompt_tokens": 5, "completion_tokens": 1},
        })

    client = LLMClient(api_base="http://llm.test/v1", api_key="key", model="m",
                       transport=httpx.MockTransport(handler))
    response = await client.chat([{"role": "user", "content": "hi"}],
                                 max_tokens=1500, disable_thinking=True)

    assert captured["max_tokens"] == 1500
    # 默认会思考的模型必须显式关闭，否则 reasoning token 会吃满输出预算
    assert captured["thinking"] == {"type": "disabled"}
    assert response.finish_reason == "stop"


async def test_streaming_call_concatenates_content_and_usage():
    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        assert body["stream"] is True
        chunks = [
            'data: {"model":"m","choices":[{"delta":{"content":"He"}}]}\n\n',
            'data: {"model":"m","choices":[{"delta":{"content":"llo"}}]}\n\n',
            'data: {"model":"m","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}\n\n',
            'data: [DONE]\n\n',
        ]
        return httpx.Response(200, content="".join(chunks).encode("utf-8"),
                              headers={"content-type": "text/event-stream"})

    client = LLMClient(api_base="http://llm.test/v1", api_key="key", model="m",
                       transport=httpx.MockTransport(handler))
    response = await client.chat([{"role": "user", "content": "hi"}], streaming=True)

    assert response.content == "Hello"
    assert response.prompt_tokens == 10
    assert response.completion_tokens == 5


async def test_tool_calling_payload_and_tool_calls_are_parsed():
    """O-01：工具 schema 必须原样发给模型，tool_calls 必须结构化返回，供有界循环执行。"""
    captured: dict = {}

    def handler(request: httpx.Request) -> httpx.Response:
        captured.update(json.loads(request.content.decode("utf-8")))
        return httpx.Response(200, json={
            "model": "m",
            "choices": [{
                "message": {
                    "content": "",
                    "tool_calls": [{
                        "id": "call-1",
                        "type": "function",
                        "function": {"name": "rag_search",
                                     "arguments": "{\"query\": \"中国平安 营收\"}"},
                    }],
                },
                "finish_reason": "tool_calls",
            }],
            "usage": {"prompt_tokens": 30, "completion_tokens": 12},
        })

    tools = [{
        "type": "function",
        "function": {"name": "rag_search", "description": "检索内部文档",
                     "parameters": {"type": "object", "properties": {"query": {"type": "string"}}}},
    }]
    client = LLMClient(api_base="http://llm.test/v1", api_key="key", model="m",
                       transport=httpx.MockTransport(handler))
    response = await client.chat([{"role": "user", "content": "hi"}], tools=tools,
                                 tool_choice="auto", disable_thinking=True)

    assert captured["tools"] == tools
    assert captured["tool_choice"] == "auto"
    assert response.finish_reason == "tool_calls"
    assert response.tool_calls[0]["id"] == "call-1"
    assert response.tool_calls[0]["function"]["name"] == "rag_search"
    assert response.prompt_tokens == 30
    assert response.completion_tokens == 12


async def test_llm_error_classifies_retryable_status_codes():
    import pytest
    from core.llm_client import LLMError

    for status, expected_retryable in ((429, True), (503, True), (408, True), (401, False), (400, False)):
        def handler(request: httpx.Request, code: int = status) -> httpx.Response:
            return httpx.Response(code, text=f"err {code}")

        client = LLMClient(api_base="http://llm.test/v1", api_key="key", model="m",
                           transport=httpx.MockTransport(handler))
        with pytest.raises(LLMError) as exc_info:
            await client.chat([{"role": "user", "content": "hi"}])
        assert exc_info.value.status_code == status
        assert exc_info.value.retryable is expected_retryable
