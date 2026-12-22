"""Shared deterministic money formatting for evidence payloads.

All amounts are converted with :class:`decimal.Decimal` — never float — and the
thousand separator is applied only after unit conversion so a value can never
mix a decimal point with a misplaced thousands comma (e.g. ``7.00,281.34亿``).
"""
from __future__ import annotations

from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
from typing import Any

_YI = Decimal("100000000")

PERIOD_LABELS = {
    "Q1": "一季报",
    "Q2": "中报",
    "Q3": "三季报",
    "H1": "中报",
    "H2": "下半年",
    "FY": "年报",
    "ANNUAL": "年报",
    "INTERIM": "中报",
    "Q1_REPORT": "一季报",
    "Q3_REPORT": "三季报",
}
CURRENCY_LABELS = {"CNY": "人民币", "HKD": "港元", "USD": "美元"}


def period_label(value: Any) -> str:
    key = str(value or "").strip().upper()
    return PERIOD_LABELS.get(key, key or "报告期")


def currency_label(value: Any) -> str:
    key = str(value or "").strip().upper()
    return CURRENCY_LABELS.get(key, key or "币种未标注")


def parse_decimal(raw: Any) -> Decimal | None:
    if raw is None:
        return None
    text = str(raw).strip().replace(",", "")
    if text in ("", "-", "--", "—"):
        return None
    try:
        value = Decimal(text)
    except (InvalidOperation, ValueError):
        return None
    return value if value.is_finite() else None


def format_amount_in_yi(raw: Any, *, unit: str = "亿") -> str | None:
    """Convert a raw yuan amount to ``亿`` with 2 decimals and thousands separators.

    Returns ``None`` when the input is missing or not a finite number, so callers
    can keep the explicit ``—`` / missing semantics instead of guessing zero.
    """
    value = parse_decimal(raw)
    if value is None:
        return None
    yi = (value / _YI).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
    return f"{yi:,.2f}{unit}"


def format_percent(raw: Any) -> str | None:
    value = parse_decimal(raw)
    if value is None:
        return None
    return f"{value.quantize(Decimal('0.01'), rounding=ROUND_HALF_UP)}%"
