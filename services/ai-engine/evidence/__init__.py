"""证据治理包：统一证据契约、四类来源适配器与有界编排。"""
from __future__ import annotations

from evidence.bundle import EvidenceBundle, EvidenceItem, normalize_bundle, summarize_report
from evidence.pipeline import EvidencePipeline
from evidence.providers import (AnnouncementEvidenceProvider, EvidenceOutcome,
                                EvidenceProvider, FundamentalEvidenceProvider,
                                FxEvidenceProvider, RagEvidenceProvider,
                                TavilySearchProvider)
from evidence.query_plan import build_query_plan

__all__ = [
    "AnnouncementEvidenceProvider",
    "EvidenceBundle",
    "EvidenceItem",
    "EvidenceOutcome",
    "EvidencePipeline",
    "EvidenceProvider",
    "FundamentalEvidenceProvider",
    "FxEvidenceProvider",
    "RagEvidenceProvider",
    "TavilySearchProvider",
    "build_query_plan",
    "normalize_bundle",
    "summarize_report",
]
