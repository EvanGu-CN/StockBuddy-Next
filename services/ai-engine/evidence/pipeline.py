"""证据编排：并发调用各 provider、去重、按可信度排序、做条数与字符预算裁剪。

预算写死在这里而不是散落在 provider 内，便于统一审计与控制单个任务的证据成本上限。
"""
from __future__ import annotations

import asyncio
import time
from typing import Any, Iterable, Sequence

from evidence.bundle import (TRUST_EXTERNAL, EvidenceBundle, EvidenceItem,
                             dedupe_url, ordered_items)

DEFAULT_MAX_ITEMS = 14
DEFAULT_MAX_CHARS = 18000
DEFAULT_MAX_WEB_ITEMS = 8


class EvidencePipeline:
    def __init__(self, providers: Sequence[Any], max_items: int = DEFAULT_MAX_ITEMS,
                 max_chars: int = DEFAULT_MAX_CHARS,
                 max_web_items: int = DEFAULT_MAX_WEB_ITEMS,
                 overall_timeout_seconds: float = 15.0) -> None:
        self._providers = list(providers or [])
        self._max_items = max(1, int(max_items))
        self._max_chars = max(1000, int(max_chars))
        self._max_web_items = max(0, int(max_web_items))
        self._overall_timeout = max(1.0, float(overall_timeout_seconds))

    @property
    def providers(self) -> list[Any]:
        return list(self._providers)

    async def gather(self, task: dict[str, Any]) -> EvidenceBundle:
        started = time.perf_counter()

        async def run(provider: Any) -> tuple[Any, BaseException | None, int]:
            timeout = float(getattr(provider, "timeout_seconds", 4.0))
            provider_started = time.perf_counter()
            try:
                outcome = await asyncio.wait_for(provider.gather(task), timeout=timeout)
                return outcome, None, int((time.perf_counter() - provider_started) * 1000)
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001 - per-provider faults must not abort the bundle
                return None, exc, int((time.perf_counter() - provider_started) * 1000)

        outcomes = await asyncio.gather(*(run(provider) for provider in self._providers))

        collected: list[EvidenceItem] = []
        counts: dict[str, int] = {}
        errors: list[str] = []
        skipped: list[str] = []
        providers_report: dict[str, Any] = {}
        degraded = False

        for provider, (outcome, failure, elapsed_ms) in zip(self._providers, outcomes):
            name = str(getattr(provider, "name", "provider"))
            if failure is not None:
                kind = "timeout" if isinstance(failure, asyncio.TimeoutError) else type(failure).__name__
                errors.append(f"{name}:{kind}")
                # O-02：拒答归因必须能指出「哪个 provider 失败、花了多久」
                providers_report[name] = {"error": kind, "items": 0, "elapsedMs": elapsed_ms}
                degraded = True
                continue
            detail = dict(getattr(outcome, "detail", None) or {})
            items = list(getattr(outcome, "items", None) or [])
            detail["items"] = len(items)
            detail["elapsedMs"] = elapsed_ms
            providers_report[name] = detail
            if detail.get("error"):
                errors.append(f"{name}:{detail['error']}")
                degraded = True
            if detail.get("skipped"):
                skipped.append(f"{name}:{detail['skipped']}")
            if detail.get("degraded"):
                degraded = True
            for item in items:
                counts[item.source_type] = counts.get(item.source_type, 0) + 1
            collected.extend(items)

        final = self._select(collected)
        report = {
            "total": len(final),
            "candidates": len(collected),
            "counts": {key: value for key, value in counts.items()},
            "returnedCounts": _count_by_source(final),
            "errors": errors,
            "skipped": skipped,
            "degraded": degraded,
            "providers": providers_report,
            "elapsedMs": int((time.perf_counter() - started) * 1000),
        }
        return EvidenceBundle(items=tuple(final), report=report)

    def _select(self, items: Iterable[EvidenceItem]) -> list[EvidenceItem]:
        return select_items(items, max_items=self._max_items, max_chars=self._max_chars,
                            max_web_items=self._max_web_items)


def select_items(items: Iterable[EvidenceItem], max_items: int = DEFAULT_MAX_ITEMS,
                 max_chars: int = DEFAULT_MAX_CHARS,
                 max_web_items: int = DEFAULT_MAX_WEB_ITEMS) -> list[EvidenceItem]:
    """Shared dedupe + trust ordering + budget trim (pipeline and O-01 tool loop)."""
    deduped: dict[str, EvidenceItem] = {}
    seen_urls: set[str] = set()
    for item in items:
        key = item.chunk_uid
        if key in deduped:
            continue
        normalized = dedupe_url(item.url)
        if normalized and normalized in seen_urls:
            continue
        deduped[key] = item
        if normalized:
            seen_urls.add(normalized)

    selected: list[EvidenceItem] = []
    budget = max(1000, int(max_chars))
    web_items = 0
    for item in ordered_items(deduped.values()):
        if len(selected) >= max(1, int(max_items)):
            break
        if item.trust_level == TRUST_EXTERNAL:
            if web_items >= max(0, int(max_web_items)):
                continue
            web_items += 1
        if len(item.content) > budget:
            continue
        budget -= len(item.content)
        selected.append(item)
    return selected


def _count_by_source(items: Iterable[EvidenceItem]) -> dict[str, int]:
    counts: dict[str, int] = {}
    for item in items:
        counts[item.source_type] = counts.get(item.source_type, 0) + 1
    return counts
