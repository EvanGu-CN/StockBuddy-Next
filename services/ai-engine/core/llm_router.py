"""LLMProviderChain: task-tier routing, retry with backoff, circuit breaker, fallback & metrics.

Plaintext API keys stay strictly inside this process and never appear in ``repr``,
logs, status snapshots, or Prometheus labels.
"""
from __future__ import annotations

import asyncio
import logging
import time
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable
from urllib.parse import urlparse

from core.llm_client import LLMClient, LLMError, LLMResponse

logger = logging.getLogger("ai_engine.llm_router")

_LATENCY_BUCKETS_MS: tuple[int, ...] = (250, 500, 1000, 2500, 5000, 10000, 30000, 60000)


def _escape_prom_label(value: str) -> str:
    return (
        str(value or "")
        .replace("\\", "\\\\")
        .replace("\n", "\\n")
        .replace('"', '\\"')
    )


def _format_labels(labels: dict[str, str]) -> str:
    parts = [f'{k}="{_escape_prom_label(v)}"' for k, v in labels.items()]
    return "{" + ",".join(parts) + "}"


def _error_reason(exc: LLMError) -> str:
    if exc.status_code is not None:
        return f"http_{exc.status_code}"
    msg = str(exc).lower()
    if "deadline" in msg:
        return "deadline"
    if "timed out" in msg or "timeout" in msg:
        return "timeout"
    if "not configured" in msg:
        return "unconfigured"
    if "no choices" in msg:
        return "no_choices"
    return "http_error"


def _should_trip_circuit(exc: LLMError) -> bool:
    if exc.retryable:
        return True
    return exc.status_code in (401, 403, 408, 429) or (
        exc.status_code is not None and exc.status_code >= 500
    )


@dataclass(frozen=True)
class ProviderSpec:
    """Configuration for one upstream OpenAI-compatible provider endpoint."""

    name: str
    api_base: str
    api_key: str = field(repr=False)
    model: str
    timeout_seconds: float = 150.0
    max_concurrency: int = 8
    client: Any | None = field(default=None, repr=False, compare=False)

    def safe_summary(self, circuit_state: str = "CLOSED") -> dict[str, Any]:
        parsed = urlparse(self.api_base or "")
        return {
            "name": self.name,
            "model": self.model,
            "host": parsed.netloc or "",
            "configured": bool(self.api_key or self.client is not None),
            "circuitState": circuit_state,
        }


class ProviderCircuitBreaker:
    """Lightweight CLOSED -> OPEN -> HALF_OPEN circuit breaker."""

    CLOSED = 0
    OPEN = 1
    HALF_OPEN = 2
    _NAMES = {0: "CLOSED", 1: "OPEN", 2: "HALF_OPEN"}

    def __init__(
        self,
        failure_threshold: int = 3,
        recovery_timeout_seconds: float = 30.0,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._failure_threshold = max(1, int(failure_threshold))
        self._recovery_timeout = max(0.0, float(recovery_timeout_seconds))
        self._clock = clock
        self._state = self.CLOSED
        self._failures = 0
        self._opened_at: float | None = None
        self._probe_in_flight = False

    def allow_request(self) -> bool:
        if self._state == self.CLOSED:
            return True
        if self._state == self.OPEN:
            if self._opened_at is not None and (self._clock() - self._opened_at) >= self._recovery_timeout:
                self._state = self.HALF_OPEN
                self._probe_in_flight = True
                return True
            return False
        # HALF_OPEN: allow exactly one probe request at a time
        if not self._probe_in_flight:
            self._probe_in_flight = True
            return True
        return False

    def record_success(self) -> None:
        self._failures = 0
        self._state = self.CLOSED
        self._opened_at = None
        self._probe_in_flight = False

    def record_failure(self) -> None:
        self._failures += 1
        if self._state == self.HALF_OPEN or self._failures >= self._failure_threshold:
            self._state = self.OPEN
            self._opened_at = self._clock()
            self._probe_in_flight = False

    def state_code(self) -> int:
        return self._state

    def state_name(self) -> str:
        return self._NAMES[self._state]


class ProviderMetrics:
    """In-process Prometheus metrics registry for LLM routing & resilience."""

    def __init__(self) -> None:
        self._requests: dict[tuple[str, str, str, str], int] = {}
        self._fallbacks: dict[tuple[str, str, str, str], int] = {}
        self._tokens: dict[tuple[str, str, str], int] = {}
        self._latency_buckets: dict[tuple[str, str, str], list[int]] = {}
        self._latency_sum: dict[tuple[str, str, str], float] = {}
        self._latency_count: dict[tuple[str, str, str], int] = {}
        self._circuit_state: dict[str, int] = {}

    def record_request(self, provider: str, model: str, route: str, outcome: str) -> None:
        key = (provider, model, route, outcome)
        self._requests[key] = self._requests.get(key, 0) + 1

    def record_fallback(self, from_provider: str, to_provider: str, route: str, reason: str) -> None:
        key = (from_provider, to_provider, route, reason)
        self._fallbacks[key] = self._fallbacks.get(key, 0) + 1

    def record_tokens(self, provider: str, model: str, prompt_tokens: int, completion_tokens: int) -> None:
        if prompt_tokens > 0:
            pk = (provider, model, "prompt")
            self._tokens[pk] = self._tokens.get(pk, 0) + int(prompt_tokens)
        if completion_tokens > 0:
            ck = (provider, model, "completion")
            self._tokens[ck] = self._tokens.get(ck, 0) + int(completion_tokens)

    def record_latency_ms(self, provider: str, model: str, route: str, latency_ms: float) -> None:
        value = max(0.0, float(latency_ms))
        key = (provider, model, route)
        buckets = self._latency_buckets.get(key)
        if buckets is None:
            buckets = [0] * len(_LATENCY_BUCKETS_MS)
            self._latency_buckets[key] = buckets
        for idx, bound in enumerate(_LATENCY_BUCKETS_MS):
            if value <= bound:
                buckets[idx] += 1
        self._latency_sum[key] = self._latency_sum.get(key, 0.0) + value
        self._latency_count[key] = self._latency_count.get(key, 0) + 1

    def set_circuit_state(self, provider: str, state_code: int) -> None:
        self._circuit_state[provider] = int(state_code)

    def snapshot(self) -> dict[str, Any]:
        return {
            "requests": [
                {"provider": p, "model": m, "route": r, "outcome": o, "count": c}
                for (p, m, r, o), c in sorted(self._requests.items())
            ],
            "fallbacks": [
                {"fromProvider": fp, "toProvider": tp, "route": r, "reason": rs, "count": c}
                for (fp, tp, r, rs), c in sorted(self._fallbacks.items())
            ],
            "tokens": [
                {"provider": p, "model": m, "type": t, "count": c}
                for (p, m, t), c in sorted(self._tokens.items())
            ],
            "circuitStates": dict(sorted(self._circuit_state.items())),
        }

    def render_prometheus(self) -> str:
        lines: list[str] = [
            "# HELP stockbuddy_ai_llm_requests_total Total LLM calls grouped by provider, model, route, and outcome.",
            "# TYPE stockbuddy_ai_llm_requests_total counter",
        ]
        for (provider, model, route, outcome), count in sorted(self._requests.items()):
            labels = _format_labels({
                "provider": provider,
                "model": model,
                "route": route,
                "outcome": outcome,
            })
            lines.append(f"stockbuddy_ai_llm_requests_total{labels} {count}")

        lines.extend([
            "# HELP stockbuddy_ai_llm_fallbacks_total Total LLM failover transitions between providers.",
            "# TYPE stockbuddy_ai_llm_fallbacks_total counter",
        ])
        for (fp, tp, route, reason), count in sorted(self._fallbacks.items()):
            labels = _format_labels({
                "from_provider": fp,
                "to_provider": tp,
                "route": route,
                "reason": reason,
            })
            lines.append(f"stockbuddy_ai_llm_fallbacks_total{labels} {count}")

        lines.extend([
            "# HELP stockbuddy_ai_llm_tokens_total Total LLM tokens consumed by provider, model, and type.",
            "# TYPE stockbuddy_ai_llm_tokens_total counter",
        ])
        for (provider, model, token_type), count in sorted(self._tokens.items()):
            labels = _format_labels({
                "provider": provider,
                "model": model,
                "type": token_type,
            })
            lines.append(f"stockbuddy_ai_llm_tokens_total{labels} {count}")

        lines.extend([
            "# HELP stockbuddy_ai_llm_latency_ms Upstream LLM call latency in milliseconds.",
            "# TYPE stockbuddy_ai_llm_latency_ms histogram",
        ])
        for key in sorted(self._latency_count):
            provider, model, route = key
            buckets = self._latency_buckets[key]
            for idx, bound in enumerate(_LATENCY_BUCKETS_MS):
                labels = _format_labels({
                    "provider": provider,
                    "model": model,
                    "route": route,
                    "le": str(bound),
                })
                lines.append(f"stockbuddy_ai_llm_latency_ms_bucket{labels} {buckets[idx]}")
            inf_labels = _format_labels({
                "provider": provider,
                "model": model,
                "route": route,
                "le": "+Inf",
            })
            base_labels = _format_labels({
                "provider": provider,
                "model": model,
                "route": route,
            })
            lines.append(f"stockbuddy_ai_llm_latency_ms_bucket{inf_labels} {self._latency_count[key]}")
            lines.append(f"stockbuddy_ai_llm_latency_ms_sum{base_labels} {self._latency_sum[key]:.2f}")
            lines.append(f"stockbuddy_ai_llm_latency_ms_count{base_labels} {self._latency_count[key]}")

        lines.extend([
            "# HELP stockbuddy_ai_llm_circuit_state Circuit breaker state per provider (0=CLOSED, 1=OPEN, 2=HALF_OPEN).",
            "# TYPE stockbuddy_ai_llm_circuit_state gauge",
        ])
        for provider, state in sorted(self._circuit_state.items()):
            labels = _format_labels({"provider": provider})
            lines.append(f"stockbuddy_ai_llm_circuit_state{labels} {state}")

        return "\n".join(lines) + "\n"


class _RoutedLLMClient:
    """Lightweight proxy bound to a logical route ('fast', 'strong', 'default')."""

    def __init__(self, chain: LLMProviderChain, route: str) -> None:
        self._chain = chain
        self._route = route

    async def chat(self, messages: list[dict[str, Any]], **kwargs: Any) -> LLMResponse:
        return await self._chain.chat(messages, route=self._route, **kwargs)

    def stream_events(self, messages: list[dict[str, Any]], **kwargs: Any):
        return self._chain.stream_events(messages, route=self._route, **kwargs)


class LLMProviderChain:
    """Routes LLM calls across tiered providers with retry, circuit breaker, and fallback."""

    def __init__(
        self,
        routes: dict[str, list[ProviderSpec]],
        *,
        max_retries: int = 2,
        backoff_base_seconds: float = 0.5,
        backoff_max_seconds: float = 4.0,
        failure_threshold: int = 3,
        recovery_timeout_seconds: float = 30.0,
        metrics: ProviderMetrics | None = None,
        sleep_fn: Callable[[float], Awaitable[None]] = asyncio.sleep,
        clock: Callable[[], float] = time.monotonic,
        time_ms_fn: Callable[[], int] | None = None,
        client_factory: Callable[..., Any] = LLMClient,
    ) -> None:
        self._routes: dict[str, list[ProviderSpec]] = {
            k: list(v) for k, v in routes.items() if v
        }
        self._max_retries = max(0, int(max_retries))
        self._backoff_base = max(0.0, float(backoff_base_seconds))
        self._backoff_max = max(self._backoff_base, float(backoff_max_seconds))
        self._metrics = metrics or ProviderMetrics()
        self._sleep = sleep_fn
        self._clock = clock
        self._time_ms = time_ms_fn or (lambda: int(time.time() * 1000))
        self._client_factory = client_factory
        self._providers: dict[str, ProviderSpec] = {}
        self._clients: dict[str, Any] = {}
        self._breakers: dict[str, ProviderCircuitBreaker] = {}
        self._semaphores: dict[str, asyncio.Semaphore] = {}

        for specs in self._routes.values():
            for spec in specs:
                if spec.name in self._providers:
                    continue
                self._providers[spec.name] = spec
                self._breakers[spec.name] = ProviderCircuitBreaker(
                    failure_threshold=failure_threshold,
                    recovery_timeout_seconds=recovery_timeout_seconds,
                    clock=clock,
                )
                self._semaphores[spec.name] = asyncio.Semaphore(max(1, int(spec.max_concurrency)))
                self._metrics.set_circuit_state(spec.name, ProviderCircuitBreaker.CLOSED)

    @property
    def metrics(self) -> ProviderMetrics:
        return self._metrics

    def for_route(self, route: str) -> _RoutedLLMClient:
        return _RoutedLLMClient(self, route or "default")

    def _candidates(self, route: str | None) -> tuple[str, list[ProviderSpec]]:
        key = (route or "default").strip() or "default"
        if key in self._routes:
            return key, self._routes[key]
        if "default" in self._routes:
            return "default", self._routes["default"]
        return key, []

    def _get_client(self, spec: ProviderSpec) -> Any:
        if spec.client is not None:
            return spec.client
        client = self._clients.get(spec.name)
        if client is None:
            client = self._client_factory(
                api_base=spec.api_base,
                api_key=spec.api_key,
                model=spec.model,
                timeout_seconds=spec.timeout_seconds,
            )
            self._clients[spec.name] = client
        return client

    def _remaining_seconds(self, deadline_epoch_ms: int | None) -> float | None:
        if deadline_epoch_ms is None:
            return None
        return (int(deadline_epoch_ms) - self._time_ms()) / 1000.0

    def _backoff_delay(self, attempt: int) -> float:
        return min(self._backoff_max, self._backoff_base * (2 ** attempt))

    async def chat(
        self,
        messages: list[dict[str, Any]],
        *,
        route: str | None = None,
        streaming: bool = False,
        temperature: float = 0.2,
        web_search: bool = False,
        thinking: bool = False,
        deadline_epoch_ms: int | None = None,
        max_tokens: int | None = None,
        disable_thinking: bool = False,
        tools: list[dict[str, Any]] | None = None,
        tool_choice: str | None = None,
    ) -> LLMResponse:
        route_name, candidates = self._candidates(route)
        if not candidates:
            raise LLMError("LLM provider chain has no configured providers", retryable=False)

        errors: list[str] = []
        last_status: int | None = None
        last_retryable = False

        for idx, spec in enumerate(candidates):
            breaker = self._breakers[spec.name]
            next_spec = candidates[idx + 1] if idx + 1 < len(candidates) else None
            if not breaker.allow_request():
                self._metrics.record_request(spec.name, spec.model, route_name, "circuit_open")
                self._metrics.set_circuit_state(spec.name, breaker.state_code())
                errors.append(f"{spec.name}:circuit_open")
                logger.warning("llm provider %s skipped (circuit OPEN) route=%s", spec.name, route_name)
                if next_spec is not None:
                    self._metrics.record_fallback(spec.name, next_spec.name, route_name, "circuit_open")
                continue

            client = self._get_client(spec)
            semaphore = self._semaphores[spec.name]
            for attempt in range(self._max_retries + 1):
                remaining = self._remaining_seconds(deadline_epoch_ms)
                if remaining is not None and remaining <= 0:
                    raise LLMError("llm deadline exceeded", retryable=False)

                started = self._clock()
                try:
                    async with semaphore:
                        response = await client.chat(
                            messages,
                            streaming=streaming,
                            temperature=temperature,
                            web_search=web_search,
                            thinking=thinking,
                            deadline_epoch_ms=deadline_epoch_ms,
                            max_tokens=max_tokens,
                            disable_thinking=disable_thinking,
                            tools=tools,
                            tool_choice=tool_choice,
                        )
                    latency_ms = (self._clock() - started) * 1000.0
                    breaker.record_success()
                    self._metrics.set_circuit_state(spec.name, breaker.state_code())
                    self._metrics.record_request(spec.name, spec.model, route_name, "success")
                    self._metrics.record_latency_ms(spec.name, spec.model, route_name, latency_ms)
                    self._metrics.record_tokens(
                        spec.name,
                        spec.model,
                        int(getattr(response, "prompt_tokens", 0) or 0),
                        int(getattr(response, "completion_tokens", 0) or 0),
                    )
                    return response
                except LLMError as exc:
                    latency_ms = (self._clock() - started) * 1000.0
                    last_status = exc.status_code
                    last_retryable = exc.retryable
                    reason = _error_reason(exc)
                    if exc.retryable and attempt < self._max_retries:
                        delay = self._backoff_delay(attempt)
                        rem_after = self._remaining_seconds(deadline_epoch_ms)
                        if rem_after is None or rem_after > 0:
                            if rem_after is not None:
                                delay = min(delay, max(0.0, rem_after))
                            self._metrics.record_request(spec.name, spec.model, route_name, "retry")
                            logger.warning(
                                "llm retry provider=%s route=%s attempt=%d/%d reason=%s delay=%.2fs",
                                spec.name, route_name, attempt + 1, self._max_retries, reason, delay,
                            )
                            if delay > 0:
                                await self._sleep(delay)
                            continue
                    self._metrics.record_request(spec.name, spec.model, route_name, "error")
                    self._metrics.record_latency_ms(spec.name, spec.model, route_name, latency_ms)
                    if _should_trip_circuit(exc):
                        breaker.record_failure()
                        self._metrics.set_circuit_state(spec.name, breaker.state_code())
                    errors.append(f"{spec.name}:{reason}")
                    if next_spec is not None:
                        self._metrics.record_fallback(spec.name, next_spec.name, route_name, reason)
                        logger.warning(
                            "llm fallback from=%s to=%s route=%s reason=%s",
                            spec.name, next_spec.name, route_name, reason,
                        )
                    break

        raise LLMError(
            f"all llm providers failed for route={route_name}: {'; '.join(errors)}",
            status_code=last_status,
            retryable=last_retryable,
        )

    async def stream_events(
        self,
        messages: list[dict[str, Any]],
        *,
        route: str | None = None,
        temperature: float = 0.2,
        web_search: bool = False,
        thinking: bool = False,
        disable_thinking: bool = False,
        max_tokens: int | None = None,
        deadline_epoch_ms: int | None = None,
    ):
        route_name, candidates = self._candidates(route)
        if not candidates:
            raise LLMError("LLM provider chain has no configured providers", retryable=False)

        errors: list[str] = []
        last_status: int | None = None
        last_retryable = False

        for idx, spec in enumerate(candidates):
            breaker = self._breakers[spec.name]
            next_spec = candidates[idx + 1] if idx + 1 < len(candidates) else None
            if not breaker.allow_request():
                self._metrics.record_request(spec.name, spec.model, route_name, "circuit_open")
                self._metrics.set_circuit_state(spec.name, breaker.state_code())
                errors.append(f"{spec.name}:circuit_open")
                logger.warning("llm stream provider %s skipped (circuit OPEN) route=%s", spec.name, route_name)
                if next_spec is not None:
                    self._metrics.record_fallback(spec.name, next_spec.name, route_name, "circuit_open")
                continue

            client = self._get_client(spec)
            semaphore = self._semaphores[spec.name]
            for attempt in range(self._max_retries + 1):
                remaining = self._remaining_seconds(deadline_epoch_ms)
                if remaining is not None and remaining <= 0:
                    raise LLMError("llm deadline exceeded", retryable=False)

                started = self._clock()
                yielded_delta = False
                prompt_tokens = 0
                completion_tokens = 0
                try:
                    async with semaphore:
                        async for event in client.stream_events(
                            messages,
                            temperature=temperature,
                            web_search=web_search,
                            thinking=thinking,
                            disable_thinking=disable_thinking,
                            max_tokens=max_tokens,
                            deadline_epoch_ms=deadline_epoch_ms,
                        ):
                            etype = event.get("type")
                            if etype == "delta" and event.get("content"):
                                yielded_delta = True
                            elif etype == "usage":
                                usage = event.get("usage") or {}
                                prompt_tokens = int(usage.get("prompt_tokens", usage.get("input_tokens", 0)) or 0)
                                completion_tokens = int(usage.get("completion_tokens", usage.get("output_tokens", 0)) or 0)
                            yield event
                    latency_ms = (self._clock() - started) * 1000.0
                    breaker.record_success()
                    self._metrics.set_circuit_state(spec.name, breaker.state_code())
                    self._metrics.record_request(spec.name, spec.model, route_name, "success")
                    self._metrics.record_latency_ms(spec.name, spec.model, route_name, latency_ms)
                    self._metrics.record_tokens(spec.name, spec.model, prompt_tokens, completion_tokens)
                    return
                except LLMError as exc:
                    latency_ms = (self._clock() - started) * 1000.0
                    last_status = exc.status_code
                    last_retryable = exc.retryable
                    reason = _error_reason(exc)
                    if yielded_delta:
                        # Never retry or switch providers once tokens have been emitted to the client.
                        self._metrics.record_request(spec.name, spec.model, route_name, "error")
                        self._metrics.record_latency_ms(spec.name, spec.model, route_name, latency_ms)
                        if _should_trip_circuit(exc):
                            breaker.record_failure()
                            self._metrics.set_circuit_state(spec.name, breaker.state_code())
                        raise
                    if exc.retryable and attempt < self._max_retries:
                        delay = self._backoff_delay(attempt)
                        rem_after = self._remaining_seconds(deadline_epoch_ms)
                        if rem_after is None or rem_after > 0:
                            if rem_after is not None:
                                delay = min(delay, max(0.0, rem_after))
                            self._metrics.record_request(spec.name, spec.model, route_name, "retry")
                            logger.warning(
                                "llm stream retry provider=%s route=%s attempt=%d/%d reason=%s delay=%.2fs",
                                spec.name, route_name, attempt + 1, self._max_retries, reason, delay,
                            )
                            if delay > 0:
                                await self._sleep(delay)
                            continue
                    self._metrics.record_request(spec.name, spec.model, route_name, "error")
                    self._metrics.record_latency_ms(spec.name, spec.model, route_name, latency_ms)
                    if _should_trip_circuit(exc):
                        breaker.record_failure()
                        self._metrics.set_circuit_state(spec.name, breaker.state_code())
                    errors.append(f"{spec.name}:{reason}")
                    if next_spec is not None:
                        self._metrics.record_fallback(spec.name, next_spec.name, route_name, reason)
                        logger.warning(
                            "llm stream fallback from=%s to=%s route=%s reason=%s",
                            spec.name, next_spec.name, route_name, reason,
                        )
                    break

        raise LLMError(
            f"all llm providers failed for route={route_name}: {'; '.join(errors)}",
            status_code=last_status,
            retryable=last_retryable,
        )

    def status_snapshot(self) -> dict[str, Any]:
        routes_view: dict[str, list[str]] = {
            route: [spec.name for spec in specs]
            for route, specs in sorted(self._routes.items())
        }
        providers_view = [
            spec.safe_summary(self._breakers[name].state_name())
            for name, spec in sorted(self._providers.items())
        ]
        return {
            "routes": routes_view,
            "providers": providers_view,
            "metrics": self._metrics.snapshot(),
        }


def bind_llm_route(llm: Any, route: str) -> Any:
    """Bind a logical route when ``llm`` is an ``LLMProviderChain``; otherwise return as-is."""
    if llm is not None and hasattr(llm, "for_route"):
        return llm.for_route(route)
    return llm


def _dedupe_specs(specs: list[ProviderSpec]) -> list[ProviderSpec]:
    seen: set[tuple[str, str, str]] = set()
    result: list[ProviderSpec] = []
    for spec in specs:
        fp = (spec.api_base.rstrip("/"), spec.model, spec.api_key)
        if fp in seen:
            continue
        seen.add(fp)
        result.append(spec)
    return result


def build_default_llm_chain(cfg: Any, metrics: ProviderMetrics | None = None) -> LLMProviderChain:
    """Build the platform ``default`` / ``fast`` / ``strong`` routing chain from Settings."""
    timeout = float(getattr(cfg, "llm_http_timeout_seconds", 150.0))
    max_conc = int(getattr(cfg, "llm_provider_max_concurrency", 8))

    primary = ProviderSpec(
        name="primary",
        api_base=getattr(cfg, "llm_api_base", "https://api.deepseek.com/v1"),
        api_key=getattr(cfg, "llm_api_key", ""),
        model=getattr(cfg, "llm_model", "deepseek-chat"),
        timeout_seconds=timeout,
        max_concurrency=max_conc,
    )

    fallback_key = str(getattr(cfg, "llm_fallback_api_key", "") or "").strip()
    fallback_spec: ProviderSpec | None = None
    if fallback_key:
        fallback_spec = ProviderSpec(
            name="fallback",
            api_base=str(getattr(cfg, "llm_fallback_api_base", "") or "https://api.deepseek.com/v1"),
            api_key=fallback_key,
            model=str(getattr(cfg, "llm_fallback_model", "") or "deepseek-chat"),
            timeout_seconds=timeout,
            max_concurrency=max_conc,
        )

    def _tier_spec(name: str, prefix: str) -> ProviderSpec | None:
        tier_base = str(getattr(cfg, f"{prefix}_api_base", "") or "").strip()
        tier_key = str(getattr(cfg, f"{prefix}_api_key", "") or "").strip()
        tier_model = str(getattr(cfg, f"{prefix}_model", "") or "").strip()
        if not (tier_base or tier_key or tier_model):
            return None
        return ProviderSpec(
            name=name,
            api_base=tier_base or primary.api_base,
            api_key=tier_key or primary.api_key,
            model=tier_model or primary.model,
            timeout_seconds=timeout,
            max_concurrency=max_conc,
        )

    fast_spec = _tier_spec("fast", "llm_fast")
    strong_spec = _tier_spec("strong", "llm_strong")

    default_route = [primary] + ([fallback_spec] if fallback_spec else [])
    fast_route = ([fast_spec] if fast_spec else []) + [primary] + ([fallback_spec] if fallback_spec else [])
    strong_route = ([strong_spec] if strong_spec else []) + [primary] + ([fallback_spec] if fallback_spec else [])

    return LLMProviderChain(
        routes={
            "default": _dedupe_specs(default_route),
            "fast": _dedupe_specs(fast_route),
            "strong": _dedupe_specs(strong_route),
        },
        max_retries=int(getattr(cfg, "llm_max_retries", 2)),
        backoff_base_seconds=float(getattr(cfg, "llm_backoff_base_seconds", 0.5)),
        backoff_max_seconds=float(getattr(cfg, "llm_backoff_max_seconds", 4.0)),
        failure_threshold=int(getattr(cfg, "llm_cb_failure_threshold", 3)),
        recovery_timeout_seconds=float(getattr(cfg, "llm_cb_recovery_seconds", 30.0)),
        metrics=metrics,
    )
