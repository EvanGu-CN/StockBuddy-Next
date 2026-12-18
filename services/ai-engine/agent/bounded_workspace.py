"""Bounded research workspace: five whitelisted tools, hard step and deadline budgets."""
from __future__ import annotations

import ast
import inspect
import time
from dataclasses import dataclass, field
from decimal import Decimal
from typing import Any, Awaitable, Callable

TOOL_WHITELIST = (
    "research_plan",
    "rag_search",
    "fetch_disclosures",
    "read_quote_snapshot",
    "decimal_calculate",
)

TOOL_SCHEMAS: dict[str, dict[str, Any]] = {
    "research_plan": {"question": "str", "method_type": "str"},
    "rag_search": {"query": "str", "market": "str", "secid": "str", "user_id": "int|null"},
    "fetch_disclosures": {"market": "str", "secid": "str"},
    "read_quote_snapshot": {"market": "str", "secid": "str"},
    "decimal_calculate": {"expression": "str"},
}

DEFAULT_MAX_TOOL_STEPS = 8


class ToolNotAllowed(RuntimeError):
    """Raised when the agent requests a tool outside the whitelist."""


class StepBudgetExceeded(RuntimeError):
    """Raised when ``max_tool_steps`` has been exhausted."""


class DeadlineExceeded(RuntimeError):
    """Raised when the wall-clock deadline has passed."""


def _now_ms() -> int:
    return int(time.time() * 1000)


def _to_decimal(value: Any) -> Decimal:
    if isinstance(value, Decimal):
        return value
    if isinstance(value, bool):
        raise ValueError("布尔值不能参与金额计算")
    if isinstance(value, int):
        return Decimal(value)
    if isinstance(value, str):
        return Decimal(value.strip())
    raise ValueError("金额计算仅支持整数、字符串或 Decimal，禁止使用 float")


def _eval_node(node: ast.AST) -> Decimal:
    if isinstance(node, ast.Expression):
        return _eval_node(node.body)
    if isinstance(node, ast.Constant):
        if isinstance(node.value, float):
            raise ValueError("禁止 float 字面量参与金额计算")
        return _to_decimal(node.value)
    if isinstance(node, ast.UnaryOp) and isinstance(node.op, (ast.UAdd, ast.USub)):
        operand = _eval_node(node.operand)
        return operand if isinstance(node.op, ast.UAdd) else -operand
    if isinstance(node, ast.BinOp) and isinstance(node.op, (ast.Add, ast.Sub, ast.Mult, ast.Div)):
        left = _eval_node(node.left)
        right = _eval_node(node.right)
        if isinstance(node.op, ast.Add):
            return left + right
        if isinstance(node.op, ast.Sub):
            return left - right
        if isinstance(node.op, ast.Mult):
            return left * right
        if right == 0:
            raise ValueError("除数不能为 0")
        return left / right
    raise ValueError("仅支持 + - * / 与括号的十进制表达式")


def decimal_calculate(expression: str) -> str:
    """Evaluate a decimal arithmetic expression without any float intermediate."""
    if not expression or not expression.strip():
        raise ValueError("计算表达式不能为空")
    try:
        parsed = ast.parse(expression, mode="eval")
        result = _eval_node(parsed)
    except ZeroDivisionError as exc:
        raise ValueError("除数不能为 0") from exc
    # normalize to a plain decimal string, never exponent notation
    normalized = result.normalize()
    if normalized == normalized.to_integral():
        return str(normalized.quantize(Decimal(1)))
    return format(normalized, "f")


@dataclass
class ToolCall:
    tool: str
    ok: bool
    detail: str = ""


@dataclass
class BoundedWorkspace:
    """Executes only whitelisted tools and stops at the step or deadline budget."""

    tools: dict[str, Callable[..., Any]]
    max_tool_steps: int = DEFAULT_MAX_TOOL_STEPS
    deadline_epoch_ms: int | None = None
    clock: Callable[[], int] = _now_ms
    calls: list[ToolCall] = field(default_factory=list)
    steps_used: int = 0

    def __post_init__(self) -> None:
        unknown = set(self.tools) - set(TOOL_WHITELIST)
        if unknown:
            raise ValueError(f"未在白名单内的工具: {sorted(unknown)}")

    @property
    def remaining_steps(self) -> int:
        return max(0, self.max_tool_steps - self.steps_used)

    def deadline_exceeded(self) -> bool:
        return self.deadline_epoch_ms is not None and self.clock() >= self.deadline_epoch_ms

    async def call(self, tool: str, **kwargs: Any) -> Any:
        if tool not in TOOL_WHITELIST:
            raise ToolNotAllowed(f"工具 {tool} 不在受控白名单内")
        handler = self.tools.get(tool)
        if handler is None:
            raise ToolNotAllowed(f"工具 {tool} 未被注册")
        if self.deadline_exceeded():
            raise DeadlineExceeded(f"工具 {tool} 调用前已超过截止时间")
        if self.steps_used >= self.max_tool_steps:
            raise StepBudgetExceeded(f"工具步数已达上限 {self.max_tool_steps}")

        self.steps_used += 1
        try:
            result = handler(**kwargs)
            if inspect.isawaitable(result):
                result = await result
        except Exception as exc:
            self.calls.append(ToolCall(tool=tool, ok=False, detail=str(exc)[:200]))
            raise
        self.calls.append(ToolCall(tool=tool, ok=True))
        return result
