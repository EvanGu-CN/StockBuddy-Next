"""Grounding checks: [chunk_uid] citation coverage and numeric consistency."""
from __future__ import annotations

import re
from dataclasses import dataclass, field
from decimal import Decimal, InvalidOperation
from typing import Any, Iterable, Mapping

_CITATION_PATTERN = re.compile(r"\[([A-Za-z0-9_.:\-]+)\]")
_NUMBER_PATTERN = re.compile(r"-?\d+(?:,\d{3})*(?:\.\d+)?")


@dataclass
class GroundingResult:
    citation_coverage: float
    numeric_mismatch: int
    citations_found: list[str] = field(default_factory=list)
    missing_citations: list[str] = field(default_factory=list)
    mismatches: list[dict[str, Any]] = field(default_factory=list)


def extract_citations(markdown: str) -> list[str]:
    """Unique citation ids in first-appearance order, ignoring markdown links."""
    seen: set[str] = set()
    ordered: list[str] = []
    for match in _CITATION_PATTERN.finditer(markdown or ""):
        uid = match.group(1)
        if uid not in seen:
            seen.add(uid)
            ordered.append(uid)
    return ordered


def _parse_number(text: str) -> Decimal | None:
    try:
        return Decimal(text.replace(",", ""))
    except (InvalidOperation, AttributeError):
        return None


def _fact_pairs(facts: Iterable[Mapping[str, Any]] | Mapping[str, Any] | None) -> list[tuple[str, Decimal]]:
    if facts is None:
        return []
    pairs: list[tuple[str, Decimal]] = []
    if isinstance(facts, Mapping):
        items = facts.items()
    else:
        items = ((fact.get("label"), fact.get("value")) for fact in facts if isinstance(fact, Mapping))
    for label, value in items:
        if not label:
            continue
        number = _parse_number(str(value)) if value is not None else None
        if number is not None:
            pairs.append((str(label), number))
    return pairs


def check_grounding(report_markdown: str, evidence_chunk_uids: Iterable[str],
                    facts: Iterable[Mapping[str, Any]] | Mapping[str, Any] | None = None,
                    tolerance: Decimal = Decimal("0.005")) -> GroundingResult:
    """Measure citation coverage against evidence and numeric deviation against key facts."""
    pool = {str(uid) for uid in evidence_chunk_uids or [] if uid}
    found = extract_citations(report_markdown)
    valid = [uid for uid in found if not pool or uid in pool]
    coverage = (len(set(valid)) / len(pool)) if pool else (1.0 if valid else 0.0)

    mismatches: list[dict[str, Any]] = []
    for label, expected in _fact_pairs(facts):
        position = (report_markdown or "").find(label)
        if position < 0:
            continue
        window = report_markdown[position + len(label): position + len(label) + 60]
        match = _NUMBER_PATTERN.search(window)
        if match is None:
            mismatches.append({"label": label, "expected": str(expected), "actual": None})
            continue
        actual = _parse_number(match.group(0))
        if actual is None:
            mismatches.append({"label": label, "expected": str(expected), "actual": None})
            continue
        allowed = abs(expected) * tolerance
        if abs(actual - expected) > allowed:
            mismatches.append({"label": label, "expected": str(expected), "actual": str(actual)})

    return GroundingResult(
        citation_coverage=round(coverage, 4),
        numeric_mismatch=len(mismatches),
        citations_found=found,
        missing_citations=sorted(pool - set(valid)),
        mismatches=mismatches,
    )
