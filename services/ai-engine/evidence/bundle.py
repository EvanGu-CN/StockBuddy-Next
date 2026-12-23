"""证据治理契约：估值/研究任务统一使用的 EvidenceItem 与 EvidenceBundle。

设计目标（对应设计稿 §2）：

* 一条证据必须能说清「从哪来、什么时候、凭什么可信」；
* 送给模型的只是有界序列化（条数 / 字符数都封顶），绝不把整篇文档塞进 prompt；
* 失败与跳过都要显式记录，`EVIDENCE_INSUFFICIENT` 才能给出可解释的归因。
"""
from __future__ import annotations

import hashlib
from dataclasses import dataclass, field
from typing import Any, Iterable

TRUST_FILED = "FILED"        # 财报 / 公告等已披露事实
TRUST_USER_DOC = "USER_DOC"  # 用户或内部上传的文档（RAG）
TRUST_EXTERNAL = "EXTERNAL"  # 外部网页，仅作待核实线索

TRUST_ORDER = {TRUST_FILED: 0, TRUST_USER_DOC: 1, TRUST_EXTERNAL: 2}

SOURCE_LABELS = {
    "RAG": "RAG 文档",
    "FUNDAMENTALS": "财报快照",
    "FINANCIAL_DETAILS": "三表明细",
    "SEGMENT_BREAKDOWN": "主营构成",
    "QUOTE": "实时行情快照",
    "VALUATION_HISTORY": "历史估值分位",
    "DIVIDEND": "分红历史",
    "FX": "汇率快照",
    "ANNOUNCEMENT": "公司公告",
    "EXTERNAL_WEB": "外部网页",
    "MCP_EXTERNAL": "外部 MCP",
    "TASK": "任务预置证据",
}

SHORT_LABELS = {
    "RAG": "RAG",
    "FUNDAMENTALS": "财报",
    "FINANCIAL_DETAILS": "三表明细",
    "SEGMENT_BREAKDOWN": "主营构成",
    "QUOTE": "行情",
    "VALUATION_HISTORY": "估值分位",
    "DIVIDEND": "分红",
    "FX": "汇率",
    "ANNOUNCEMENT": "公告",
    "EXTERNAL_WEB": "网页",
    "MCP_EXTERNAL": "MCP",
    "TASK": "预置",
}

MAX_ITEM_CHARS = 2800


def stable_uid(prefix: str, *parts: Any) -> str:
    """Deterministic evidence id so the same source always maps to the same uid."""
    digest = hashlib.sha256("|".join(str(part) for part in parts).encode("utf-8")).hexdigest()[:20]
    return f"{prefix}:{digest}"


@dataclass(frozen=True)
class EvidenceItem:
    chunk_uid: str
    source_type: str
    trust_level: str
    title: str
    content: str
    market: str
    secid: str
    url: str | None = None
    as_of: str | None = None

    @property
    def trust_rank(self) -> int:
        return TRUST_ORDER.get(self.trust_level, len(TRUST_ORDER))

    def to_prompt_item(self) -> dict[str, Any]:
        """Bounded shape consumed by ``valuation.prompts.build_stage1_messages``."""
        text = " ".join(str(self.content or "").split())
        return {
            "chunk_uid": self.chunk_uid,
            "source_type": self.source_type,
            "trust_level": self.trust_level,
            "title": self.title,
            "content": text[:MAX_ITEM_CHARS],
            "url": self.url,
            "as_of": self.as_of,
        }


@dataclass(frozen=True)
class EvidenceBundle:
    items: tuple[EvidenceItem, ...] = ()
    report: dict[str, Any] = field(default_factory=dict)

    def prompt_items(self) -> list[dict[str, Any]]:
        return [item.to_prompt_item() for item in self.items]

    def is_empty(self) -> bool:
        return not self.items

    @classmethod
    def empty(cls, report: dict[str, Any] | None = None) -> "EvidenceBundle":
        base = {"total": 0, "counts": {}, "errors": [], "skipped": [], "degraded": False}
        base.update(report or {})
        return cls(items=(), report=base)


def normalize_bundle(raw: Any, task: dict[str, Any] | None = None) -> EvidenceBundle:
    """Coerce a provider return value / Kafka ``evidence`` payload into a bundle."""
    if isinstance(raw, EvidenceBundle):
        return raw
    task = task or {}
    market = str(task.get("market") or "")
    secid = str(task.get("secid") or "")
    items: list[EvidenceItem] = []
    for entry in raw or []:
        if isinstance(entry, EvidenceItem):
            items.append(entry)
            continue
        if not isinstance(entry, dict):
            continue
        content = str(entry.get("content") or entry.get("text") or "").strip()
        if not content:
            continue
        uid = str(entry.get("chunk_uid") or entry.get("chunkUid") or "").strip()
        items.append(EvidenceItem(
            chunk_uid=uid or stable_uid("task", market, secid, content[:64]),
            source_type=str(entry.get("source_type") or "TASK"),
            trust_level=str(entry.get("trust_level") or TRUST_USER_DOC),
            title=str(entry.get("title") or ""),
            content=content,
            market=str(entry.get("market") or market),
            secid=str(entry.get("secid") or secid),
            url=entry.get("url"),
            as_of=entry.get("as_of"),
        ))
    if not items:
        return EvidenceBundle.empty({"total": 0, "counts": {}, "errors": [], "skipped": [],
                                     "degraded": False})
    counts: dict[str, int] = {}
    for item in items:
        counts[item.source_type] = counts.get(item.source_type, 0) + 1
    return EvidenceBundle(items=tuple(items), report={
        "total": len(items),
        "counts": counts,
        "errors": [],
        "skipped": [],
        "degraded": False,
    })


def summarize_report(report: dict[str, Any] | None) -> str:
    """Human-readable one-liner used in the refusal message."""
    report = report or {}
    counts = report.get("counts") or {}
    parts = [f"{SHORT_LABELS.get(key, key)} {counts.get(key, 0)}" for key in SHORT_LABELS]
    text = " / ".join(parts)
    errors = [str(item) for item in (report.get("errors") or []) if item]
    skipped = [str(item) for item in (report.get("skipped") or []) if item]
    if errors:
        text += "；错误 " + ", ".join(errors[:3])
    if skipped:
        text += "；跳过 " + ", ".join(skipped[:3])
    return text


def dedupe_url(url: str | None) -> str:
    """Normalize a URL so the same page from two queries only counts once."""
    text = str(url or "").strip()
    if not text:
        return ""
    from urllib.parse import urlsplit, urlunsplit

    try:
        parts = urlsplit(text)
    except ValueError:
        return text
    path = parts.path.rstrip("/") or "/"
    return urlunsplit((parts.scheme.lower(), parts.netloc.lower(), path, "", ""))


def ordered_items(items: Iterable[EvidenceItem]) -> list[EvidenceItem]:
    """Stable order: filed facts first, then user docs, then external pages."""
    return sorted(items, key=lambda item: item.trust_rank)
