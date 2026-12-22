"""O-05：RRF 之后的轻量规则重排（交叉特征，无外部模型依赖）。

召回（dense + BM25）→ RRF 融合 → **重排** → 时效性/冲突标注。重排只改排序，
不改写证据内容；所有特征都是可解释的确定性数值，便于离线评测与线上排障。

特征与权重（合计 1.0）：

* ``lexical``   查询词项在切片中的覆盖率（0.35）
* ``phrase``    查询连续词序列在切片中的最长命中比例（0.15）
* ``trust``     来源可信度：官方年报/中报/季报/公告 > 内部文档 > 未标注（0.20）
* ``freshness`` 报告期时效性：FRESH > RECENT > STALE > UNKNOWN（0.15）
* ``retrieval`` RRF 融合名次（池内百分位），保证重排不会完全推翻召回（0.15）
"""
from __future__ import annotations

import re
from datetime import date, datetime
from typing import Any

from rag.freshness import UNKNOWN, freshness_state, parse_as_of

# 与 hybrid_retriever 的 tokenizer 保持同一口径；此处独立实现避免循环 import
_TOKEN_PATTERN = re.compile(r"[A-Za-z0-9]+|[\u4e00-\u9fff]")

OFFICIAL_SOURCES = {"ANNUAL_REPORT", "INTERIM_REPORT", "QUARTERLY_REPORT", "ANNOUNCEMENT"}
_SOURCE_TRUST = {
    "ANNUAL_REPORT": 1.0,
    "INTERIM_REPORT": 0.95,
    "QUARTERLY_REPORT": 0.9,
    "ANNOUNCEMENT": 0.9,
    "OTHER": 0.5,
}
_DEFAULT_TRUST = 0.4
_FRESHNESS_WEIGHT = {"FRESH": 1.0, "RECENT": 0.8, "STALE": 0.5, UNKNOWN: 0.45}

WEIGHTS = {"lexical": 0.35, "phrase": 0.15, "trust": 0.2,
           "freshness": 0.15, "retrieval": 0.15}


def _tokens(text: str) -> list[str]:
    return _TOKEN_PATTERN.findall((text or "").lower())


def _lexical_coverage(query_tokens: list[str], content_tokens: list[str]) -> float:
    if not query_tokens:
        return 0.0
    unique_query = set(query_tokens)
    unique_content = set(content_tokens)
    return len(unique_query & unique_content) / len(unique_query)


def _phrase_ratio(query_tokens: list[str], content_tokens: list[str]) -> float:
    """最长连续命中长度 / 查询长度；用于区分「词都在」与「原句在」。"""
    if not query_tokens or not content_tokens:
        return 0.0
    best = 0
    previous = [0] * (len(content_tokens) + 1)
    for query_token in query_tokens:
        current = [0] * (len(content_tokens) + 1)
        for index, content_token in enumerate(content_tokens, start=1):
            if query_token == content_token:
                current[index] = previous[index - 1] + 1
                best = max(best, current[index])
        previous = current
    return best / len(query_tokens)


def source_trust(source_type: Any) -> float:
    return _SOURCE_TRUST.get(str(source_type or "").upper(), _DEFAULT_TRUST)


def rerank_candidates(query: str, candidates: list[dict[str, Any]],
                      now: datetime | date | None = None) -> list[dict[str, Any]]:
    """对 RRF 融合池重排；``candidates`` 需含 ``document`` 与 ``rank``（0 起）。"""
    query_tokens = _tokens(query)
    pool_size = max(1, len(candidates))
    reranked: list[dict[str, Any]] = []
    for candidate in candidates:
        document = candidate.get("document") or {}
        content = str(document.get("content") or "")
        content_tokens = _tokens(content)
        fresh = freshness_state(
            document.get("as_of") or parse_as_of(document.get("fiscal_period")), now=now)
        state = fresh["state"]
        source_type = str(document.get("source_type") or "").upper()
        section_hit = bool(set(query_tokens) & set(_tokens(str(document.get("section_path") or ""))))
        rank = int(candidate.get("rank") or 0)
        retrieval = (pool_size - rank) / pool_size

        lexical = _lexical_coverage(query_tokens, content_tokens)
        phrase = _phrase_ratio(query_tokens, content_tokens)
        trust = source_trust(source_type)
        freshness = _FRESHNESS_WEIGHT.get(state, _FRESHNESS_WEIGHT[UNKNOWN])

        score = (WEIGHTS["lexical"] * lexical + WEIGHTS["phrase"] * phrase
                 + WEIGHTS["trust"] * trust + WEIGHTS["freshness"] * freshness
                 + WEIGHTS["retrieval"] * retrieval)

        reasons: list[str] = []
        source_labels = {
            "ANNUAL_REPORT": "年报",
            "INTERIM_REPORT": "中报",
            "QUARTERLY_REPORT": "季报",
            "ANNOUNCEMENT": "公告",
            "RESEARCH": "研报",
            "OTHER": "文档",
        }
        freshness_labels = {
            "FRESH": "最新",
            "RECENT": "较新",
            "AGING": "较旧",
            "STALE": "过期",
        }
        if lexical >= 0.5:
            reasons.append(f"词项覆盖 {lexical:.2f}")
        if phrase >= 0.5:
            reasons.append(f"短语命中 {phrase:.2f}")
        if source_type in OFFICIAL_SOURCES:
            reasons.append(f"官方披露 · {source_labels.get(source_type, '公告')}")
        if state != UNKNOWN:
            reasons.append(f"时效性 · {freshness_labels.get(state, state)}")
        if section_hit:
            reasons.append("章节命中")
        if not reasons:
            reasons.append(f"融合名次 {rank + 1}")

        reranked.append({
            **candidate,
            "rerank_score": round(score, 4),
            "rerank_reasons": reasons[:4],
            "freshness": state,
            "as_of": fresh["asOf"],
            "age_days": fresh["ageDays"],
        })
    reranked.sort(key=lambda entry: (-entry["rerank_score"], entry["rank"],
                                     str((entry.get("document") or {}).get("chunk_uid") or "")))
    return reranked
