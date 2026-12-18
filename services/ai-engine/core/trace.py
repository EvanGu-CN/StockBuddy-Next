"""O-04: trace-id context shared by the Kafka worker, internal HTTP and logs.

The Java core-api creates one trace id per request/batch, writes it into the outbox
payload and the ``ai_batches`` row. This module binds that id into a ``ContextVar`` so
every Python log line and every result event carries the same value; the console format
includes ``%(trace_id)s`` via :class:`TraceLogFilter`.
"""
from __future__ import annotations

import logging
from contextvars import ContextVar

_trace_id: ContextVar[str] = ContextVar("stockbuddy_trace_id", default="-")


def current_trace_id() -> str:
    return _trace_id.get()


def bind_trace(trace_id: str | None) -> None:
    value = str(trace_id or "").strip()
    _trace_id.set(value or "-")


class TraceLogFilter(logging.Filter):
    def filter(self, record: logging.LogRecord) -> bool:
        record.trace_id = current_trace_id()
        return True


def install_trace_filter() -> None:
    """Attach the filter to every root handler (propagated records are filtered there)."""
    for handler in logging.getLogger().handlers:
        if not any(isinstance(item, TraceLogFilter) for item in handler.filters):
            handler.addFilter(TraceLogFilter())


def with_trace(event: dict) -> dict:
    """Echo the current trace id on an outgoing event unless the runner already set one."""
    if not event.get("traceId"):
        event["traceId"] = current_trace_id()
    return event
