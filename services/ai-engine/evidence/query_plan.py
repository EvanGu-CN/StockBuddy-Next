"""有界查询计划：联网取证到底花几次搜索，由估值模式决定（设计稿 §修订）。

纯函数、无 IO，便于单测；provider 只负责按计划执行，不自行发明查询。
"""
from __future__ import annotations

from typing import Any

QUICK = "QUICK"
COMPREHENSIVE = "COMPREHENSIVE"

MAX_QUERIES = {QUICK: 2, COMPREHENSIVE: 4}


def normalize_mode(value: Any) -> str:
    text = str(value or COMPREHENSIVE).strip().upper()
    return QUICK if text == QUICK else COMPREHENSIVE


def stock_code(secid: str) -> str:
    text = str(secid or "").strip()
    return text.split(".", 1)[-1] if "." in text else text


def build_query_plan(task: dict[str, Any], mode: Any = None, max_queries: int | None = None) -> list[str]:
    """QUICK 2 条、COMPREHENSIVE 4 条；始终同时带股票名与代码，避免搜到同名的别家。"""
    name = str(task.get("stockName") or task.get("stock_name") or "").strip()
    code = stock_code(str(task.get("secid") or ""))
    label = " ".join(part for part in (name, code) if part) or code
    resolved = normalize_mode(mode if mode is not None else task.get("valuationMode"))

    if resolved == QUICK:
        queries = [
            f"{label} 最新财报 业绩",
            f"{label} 公司公告 重大事项",
        ]
    else:
        queries = [
            f"{label} 最新财报 营收 净利润 现金流",
            f"{label} 盈利预测 一致预期 估值 同业对比",
            f"{label} 公告 分红 回购 增持 减持",
            f"{label} 行业 竞争 格局 风险",
        ]

    deduped: list[str] = []
    seen: set[str] = set()
    for query in queries:
        cleaned = " ".join(str(query or "").split())
        if not cleaned or cleaned.lower() in seen:
            continue
        seen.add(cleaned.lower())
        deduped.append(cleaned)

    limit = max_queries if isinstance(max_queries, int) and max_queries > 0 else MAX_QUERIES[resolved]
    return deduped[:max(1, limit)]
