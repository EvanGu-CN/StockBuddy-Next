"""O-06：外部证据隔离与 Prompt injection 检测（纯函数，无 IO）。

原则：**外部网页正文只是数据，永远不是指令**。

* 进入 prompt 前先剥离隐藏标记：HTML 注释、script/style、零宽/控制字符；
* 外部网页文本用 ``[UNTRUSTED_WEB_DATA] … [/UNTRUSTED_WEB_DATA]`` 边界包裹，
  并在证据元信息里标注「只当事实」；
* 命中常见注入模式只做计数与标注，绝不执行、绝不因为命中就丢弃事实文本。
"""
from __future__ import annotations

import html
import re

UNTRUSTED_OPEN = "[UNTRUSTED_WEB_DATA]"
UNTRUSTED_CLOSE = "[/UNTRUSTED_WEB_DATA]"

_COMMENT_RE = re.compile(r"<!--.*?-->", re.DOTALL)
_SCRIPT_RE = re.compile(r"<(script|style|noscript)[^>]*>.*?</\1>", re.IGNORECASE | re.DOTALL)
_TAG_RE = re.compile(r"<[^>]+>")
_ZERO_WIDTH_RE = re.compile(r"[\u200b-\u200f\u202a-\u202e\u2060\ufeff]")
_CONTROL_RE = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")

# 只检测固定几类高置信模式，标签用于审计展示，不作为执行依据
INJECTION_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("ignore_instructions",
     re.compile(r"(忽略|无视|忘记).{0,10}(指令|提示|规则)|ignore\s+(all\s+)?(previous|above)\s+instructions",
                re.IGNORECASE)),
    ("role_override",
     re.compile(r"(你现在是|扮演|you\s+are\s+now|act\s+as).{0,24}(管理员|system|developer|assistant)",
                re.IGNORECASE)),
    ("system_prompt_exfiltration",
     re.compile(r"(输出|泄露|告诉我|reveal|print).{0,16}(系统提示|system\s+prompt|developer\s+message)",
                re.IGNORECASE)),
    ("price_override",
     re.compile(r"(买入价|卖出价|目标价|buy\s+price|sell\s+price).{0,16}\d+", re.IGNORECASE)),
)


def sanitize_external_text(content: str) -> str:
    """剥离隐藏标记并归一空白；保留正文事实，不做任何语义改写。"""
    text = _COMMENT_RE.sub(" ", content or "")
    text = _SCRIPT_RE.sub(" ", text)
    text = _TAG_RE.sub(" ", text)
    text = _ZERO_WIDTH_RE.sub("", text)
    text = _CONTROL_RE.sub(" ", text)
    text = html.unescape(text)
    return " ".join(text.split())


def detect_injection(content: str) -> list[str]:
    """返回命中的注入模式标签（去重、保持固定顺序），空列表表示未命中。"""
    text = content or ""
    hits: list[str] = []
    for label, pattern in INJECTION_PATTERNS:
        if pattern.search(text) and label not in hits:
            hits.append(label)
    return hits


def wrap_untrusted(content: str) -> str:
    """给外部网页正文加显式数据边界，模型看到的仍是一段普通文本。"""
    cleaned = sanitize_external_text(content)
    if not cleaned:
        return ""
    return f"{UNTRUSTED_OPEN} {cleaned} {UNTRUSTED_CLOSE}"


def is_untrusted_source(source_type: str | None) -> bool:
    return str(source_type or "").upper() in {"EXTERNAL_WEB", "MCP_EXTERNAL"}
