"""O-05：证据时效性判断与「同一指标不同报告期」冲突标注。

纯函数、无 IO：输入是检索到的切片（``chunk_uid/content/fiscal_period/as_of``），
输出是确定性的时效状态与冲突列表，便于单测与前端复现。

口径：
* 时效性按报告期锚点日（年报 12-31、中期 06-30、一季度 03-31、三季度 09-30）
  到当天的自然日差计算，缺失/不可解析一律 ``UNKNOWN``，绝不猜日期；
* 冲突只在「同一指标、不同报告期、数值确实不同」时报告；单位不同（如亿元 vs 亿港元）
  不做换算比较，宁可漏报也不误报。
"""
from __future__ import annotations

import calendar
import re
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
from typing import Any

SHANGHAI = timezone(timedelta(hours=8))

FRESH = "FRESH"
RECENT = "RECENT"
STALE = "STALE"
UNKNOWN = "UNKNOWN"

# 年报披露有一年滞后，270 天内视为新鲜、540 天内视为近期，再久标记偏旧。
FRESH_MAX_DAYS = 270
RECENT_MAX_DAYS = 540

_ISO_DATE = re.compile(r"^(\d{4})-(\d{1,2})-(\d{1,2})(?:[T ].*)?$")
_SLASH_DATE = re.compile(r"^(\d{4})/(\d{1,2})/(\d{1,2})$")
_COMPACT_DATE = re.compile(r"^(\d{4})(\d{2})(\d{2})$")
_YEAR_MONTH = re.compile(r"^(\d{4})-(\d{1,2})$")
_YEAR_ONLY = re.compile(r"^(\d{4})$")
_CODE_PERIOD = re.compile(r"^(\d{4})\s*([AHQ][1-4]?)$", re.IGNORECASE)
_CN_PERIOD = re.compile(r"(\d{4})\s*年\s*(年度|年报|年報|中期|半年度|半年报|一季度|第一季度|三季度|第三季度)")

_ANCHORS = {
    "年度": (12, 31), "年报": (12, 31), "年報": (12, 31),
    "中期": (6, 30), "半年度": (6, 30), "半年报": (6, 30),
    "一季度": (3, 31), "第一季度": (3, 31),
    "三季度": (9, 30), "第三季度": (9, 30),
}


def _safe_date(year: int, month: int, day: int) -> date | None:
    try:
        return date(year, month, day)
    except ValueError:
        return None


def parse_as_of(value: Any) -> date | None:
    """把 ``fiscal_period`` / ``as_of`` 归一为报告期锚点日，无法解析返回 ``None``。"""
    text = str(value or "").strip()
    if not text:
        return None
    for pattern in (_ISO_DATE, _SLASH_DATE, _COMPACT_DATE):
        match = pattern.match(text)
        if match:
            return _safe_date(int(match.group(1)), int(match.group(2)), int(match.group(3)))
    match = _YEAR_MONTH.match(text)
    if match:
        year, month = int(match.group(1)), int(match.group(2))
        if 1 <= month <= 12:
            return _safe_date(year, month, calendar.monthrange(year, month)[1])
        return None
    match = _YEAR_ONLY.match(text)
    if match:
        return _safe_date(int(match.group(1)), 12, 31)
    match = _CODE_PERIOD.match(text)
    if match:
        year, code = int(match.group(1)), match.group(2).upper()
        month_day = {"A": (12, 31), "H1": (6, 30), "H2": (12, 31),
                     "Q1": (3, 31), "Q2": (6, 30), "Q3": (9, 30), "Q4": (12, 31)}
        anchor = month_day.get(code)
        return _safe_date(year, *anchor) if anchor else None
    match = _CN_PERIOD.search(text)
    if match:
        anchor = _ANCHORS.get(match.group(2))
        if anchor:
            return _safe_date(int(match.group(1)), *anchor)
        return None
    # 只写了「2024 年」也按年度锚点处理，其余自然语言不猜
    year_only = re.fullmatch(r"(\d{4})\s*年", text)
    if year_only:
        return _safe_date(int(year_only.group(1)), 12, 31)
    return None


def freshness_state(as_of: Any, now: datetime | date | None = None) -> dict[str, Any]:
    """返回 ``{state, asOf, ageDays}``；缺失日期为 ``UNKNOWN`` 而不是按 0 天处理。"""
    anchor = as_of if isinstance(as_of, date) else parse_as_of(as_of)
    if anchor is None:
        return {"state": UNKNOWN, "asOf": None, "ageDays": None}
    today = _today(now)
    age_days = max(0, (today - anchor).days)
    if age_days <= FRESH_MAX_DAYS:
        state = FRESH
    elif age_days <= RECENT_MAX_DAYS:
        state = RECENT
    else:
        state = STALE
    return {"state": state, "asOf": anchor.isoformat(), "ageDays": age_days}


def _today(now: datetime | date | None) -> date:
    if isinstance(now, datetime):
        return now.astimezone(SHANGHAI).date() if now.tzinfo else now.date()
    if isinstance(now, date):
        return now
    return datetime.now(SHANGHAI).date()


# ---------------------------------------------------------------------------
# 指标冲突：同一指标 + 不同报告期 + 数值不同
# ---------------------------------------------------------------------------

_MONEY_CN = r"(-?\d+(?:\.\d+)?)\s*(亿元|亿港元|亿美元|万元|万港元|万美元|亿|万|元|港元|美元)"
_MONEY_EN = r"(-?\d+(?:\.\d+)?)\s*((?:CNY|HKD|USD)\s*(?:billion|million|bn|mn)|billion|million|bn|mn)"
_PERCENT = r"(-?\d+(?:\.\d+)?)\s*(%)"

# 指标别名 → (维度, 正则组)；每个正则第 1 组数值、第 2 组单位（百分点/金额）
# 港股英文公告与 A 股中文年报共用同一套指标口径，命中任一语言即可比较。
_METRIC_PATTERNS: tuple[tuple[str, str, tuple[re.Pattern[str], ...]], ...] = (
    ("营业收入", "money", (
        re.compile(r"(?:营业总收入|营业收入|营收)[^\d%]{0,12}?" + _MONEY_CN),
        re.compile(r"(?:total\s+revenue|revenue)[^\d%]{0,16}?" + _MONEY_EN, re.IGNORECASE),
    )),
    ("归母净利润", "money", (
        re.compile(r"(?:归母净利润|归母净利|净利润)[^\d%]{0,12}?" + _MONEY_CN),
        re.compile(r"net\s+(?:profit|income)[^\d%]{0,16}?" + _MONEY_EN, re.IGNORECASE),
    )),
    ("经营现金流", "money", (
        re.compile(r"(?:经营活动现金流量净额|经营现金流)[^\d%]{0,12}?" + _MONEY_CN),
        re.compile(r"operating\s+cash\s+flow[^\d%]{0,16}?" + _MONEY_EN, re.IGNORECASE),
    )),
    ("毛利率", "percent", (
        re.compile(r"毛利率[^\d%]{0,8}?" + _PERCENT),
        re.compile(r"gross\s+margin[^\d%]{0,8}?" + _PERCENT, re.IGNORECASE),
    )),
    ("净利率", "percent", (
        re.compile(r"净利率[^\d%]{0,8}?" + _PERCENT),
        re.compile(r"net\s+margin[^\d%]{0,8}?" + _PERCENT, re.IGNORECASE),
    )),
    ("ROE", "percent", (
        re.compile(r"ROE[^\d%]{0,8}?" + _PERCENT, re.IGNORECASE),
    )),
    ("资产负债率", "percent", (
        re.compile(r"资产负债率[^\d%]{0,8}?" + _PERCENT),
        re.compile(r"(?:debt[- ]to[- ]asset|gearing)\s+ratio[^\d%]{0,8}?" + _PERCENT,
                   re.IGNORECASE),
    )),
    ("每股收益", "per_share", (
        re.compile(r"(?:每股收益|EPS)[^\d%]{0,8}?(-?\d+(?:\.\d+)?)\s*(元)?", re.IGNORECASE),
    )),
)

_UNIT_CANONICAL = {"亿元": "亿元", "亿": "亿元", "万元": "万元", "万": "万元",
                   "元": "元", "亿港元": "亿港元", "亿美元": "亿美元",
                   "万港元": "万港元", "万美元": "万美元", "%": "%", "": "元"}
_EN_UNIT = re.compile(r"^(CNY|HKD|USD)?\s*(BILLION|MILLION|BN|MN)$", re.IGNORECASE)


def _canonical_unit(unit: str) -> str:
    text = str(unit or "").strip()
    if text in _UNIT_CANONICAL:
        return _UNIT_CANONICAL[text]
    match = _EN_UNIT.match(text)
    if match:
        scale = {"BN": "BILLION", "MN": "MILLION"}.get(match.group(2).upper(),
                                                       match.group(2).upper())
        currency = f"{match.group(1).upper()} " if match.group(1) else ""
        return f"{currency}{scale}"
    return text


def _decimal(raw: str) -> Decimal | None:
    try:
        return Decimal(raw)
    except (InvalidOperation, TypeError, ValueError):
        return None


def _observations(item: dict[str, Any]) -> list[dict[str, Any]]:
    """从一条切片中抽取每个指标的首个可比较数值（每指标每切片只取一次）。"""
    content = str(item.get("content") or "")
    if not content:
        return []
    found: list[dict[str, Any]] = []
    for metric, dimension, patterns in _METRIC_PATTERNS:
        match = None
        for pattern in patterns:
            match = pattern.search(content)
            if match:
                break
        if match is None:
            continue
        value = _decimal(match.group(1))
        if value is None:
            continue
        unit = _canonical_unit(match.group(2) or "")
        unit_raw = match.group(2) or ""
        separator = " " if unit_raw[:1].isalpha() else ""
        found.append({
            "metric": metric,
            "dimension": dimension,
            "value": value,
            "valueRaw": f"{match.group(1)}{separator}{unit_raw}",
            "unit": unit,
            "chunkUid": str(item.get("chunk_uid") or ""),
            "period": str(item.get("as_of") or item.get("fiscal_period")
                          or item.get("chunk_uid") or ""),
            "asOf": item.get("as_of"),
        })
    return found


def _is_example_item(item: dict[str, Any]) -> bool:
    """Skip demo/example records from conflict alerts so they never collide with real filings."""
    content = str(item.get("content") or "").lstrip()
    title = str(item.get("document_title") or item.get("title") or "").strip()
    file_name = str(item.get("file_name") or "").strip().lower()
    lowered_content = content.lower()
    if lowered_content.startswith("example data:") or content.startswith(("【示例】", "【示例数据】")):
        return True
    if file_name.endswith("-demo.pdf") or "【示例" in title:
        return True
    return False


_FLOW_METRICS = frozenset({"营业收入", "归母净利润", "扣非归母净利润", "经营现金流"})


def _period_kind(period: str) -> str:
    upper = str(period or "").upper()
    if upper.endswith("A") or upper.endswith("-12-31") or "年报" in upper:
        return "ANNUAL"
    if upper.endswith("H1") or upper.endswith("-06-30") or "中报" in upper or "半年" in upper:
        return "H1"
    if upper.endswith("Q1") or upper.endswith("-03-31") or "一季" in upper:
        return "Q1"
    if upper.endswith("Q3") or upper.endswith("-09-30") or "三季" in upper:
        return "Q3"
    return "OTHER"


def detect_conflicts(items: list[dict[str, Any]], limit: int = 3) -> list[dict[str, Any]]:
    """同一指标在可比报告期上数值不同则标记冲突，最多返回 ``limit`` 条。"""
    by_metric: dict[str, list[dict[str, Any]]] = {}
    for item in items:
        if _is_example_item(item):
            continue
        for observation in _observations(item):
            by_metric.setdefault(observation["metric"], []).append(observation)

    conflicts: list[dict[str, Any]] = []
    for metric, observations in by_metric.items():
        # 按 (period, value) 去重，避免同一报告期/同一数值重复塞进冲突列表
        deduped: list[dict[str, Any]] = []
        seen_pairs: set[tuple[str, Decimal]] = set()
        for entry in observations:
            key = (entry["period"], entry["value"])
            if key in seen_pairs:
                continue
            seen_pairs.add(key)
            deduped.append(entry)

        periods = {entry["period"] for entry in deduped if entry["period"]}
        values = {entry["value"] for entry in deduped}
        units = {entry["unit"] for entry in deduped}
        if len(periods) < 2 or len(values) < 2 or len(units) != 1:
            continue  # 单位不同不换算比较，避免跨币种/跨量纲误报

        if metric in _FLOW_METRICS:
            kinds = {_period_kind(entry["period"]) for entry in deduped if entry["period"]}
            if len(kinds) > 1:
                continue  # 累计流量指标（如年报 vs 中报/季报）天然不同量级，不标为冲突

        dimension = deduped[0]["dimension"]
        if dimension == "money":
            min_v = min(values)
            max_v = max(values)
            denom = max(abs(min_v), abs(max_v))
            if denom > 0 and (max_v - min_v) / denom <= Decimal("0.001"):
                continue  # 金额四舍五入差异 <= 0.1%（如 7281.34 vs 7281.3）不视为冲突

        # 优先选取数值确实不同的代表观测，避免前几条全是重复值
        distinct_obs: list[dict[str, Any]] = []
        seen_values: set[Decimal] = set()
        for entry in deduped:
            if entry["value"] in seen_values:
                continue
            seen_values.add(entry["value"])
            distinct_obs.append(entry)
            if len(distinct_obs) >= limit:
                break

        conflicts.append({
            "metric": metric,
            "note": "同一指标在不同报告期取值不同，引用时必须绑定报告期",
            "values": [{
                "value": entry["valueRaw"],
                "asOf": entry["asOf"] or entry["period"] or None,
                "chunkUid": entry["chunkUid"],
            } for entry in distinct_obs],
        })
        if len(conflicts) >= limit:
            break
    return conflicts


def conflict_metrics_by_chunk(conflicts: list[dict[str, Any]]) -> dict[str, list[str]]:
    """把冲突展开成「切片 → 冲突指标」，供前端在命中卡片上打标。"""
    mapping: dict[str, list[str]] = {}
    for conflict in conflicts:
        for value in conflict.get("values") or []:
            uid = str(value.get("chunkUid") or "")
            if not uid:
                continue
            metrics = mapping.setdefault(uid, [])
            if conflict["metric"] not in metrics:
                metrics.append(conflict["metric"])
    return mapping
