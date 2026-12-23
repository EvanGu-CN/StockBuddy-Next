"""Holding-health runner: deterministic risk analysis + optional narrative.

The snapshot is built by Java and contains only the caller's own positions, cost, weights
and stored ladder distances. This runner never invents a buy/sell target price: it reports
concentration, currency exposure, ladder deviation and discipline flags, then optionally
asks the LLM for a short narrative that is discarded if it mentions target prices.
"""
from __future__ import annotations

import re
from typing import Any, Awaitable, Callable

from agent.ask_dyp import contains_forbidden_price_tier
from core.llm_client import LLMError
from core.llm_provider import ByokProfileError, ResolvedLLM, make_task_resolver
from core.llm_router import bind_llm_route

PROMPT_VERSION = "holding-health-v1"
ENGINE_NAME = "holding-health-deterministic-v1"

SYSTEM_PROMPT = """你是严谨的持仓风险体检助手。只根据给定的脱敏持仓快照与规则分析事实作答：
1. 分币种独立评估集中度、现金缓冲（股票仓位 vs 现金占比）、档位偏离与纪律风险，不得跨币种 1:1 相加；
2. 若快照已提供 totalAssets/equityPct/cashPct 或 ladder 档位偏离，必须直接结合它们给出实质建议，禁止误称“数据缺失”；
3. 严禁给出任何买入价、卖出价、目标价或分档建议；
4. 严禁输出英文内部字段名（如 focusNote、totalAssets 等）；若未指定重点关注项，直接围绕组合整体结构解读，不要提及“未提供重点关注”；
5. 真正缺失的数据才明确说“数据缺失”，不得猜测或补零；
6. 用中文输出结构清晰、论据充分的分析要点。"""


class HoldingHealthRunner:
    def __init__(self, llm_client: Any | None = None,
                 llm_resolver: Callable[[dict[str, Any]], Awaitable[ResolvedLLM]] | None = None,
                 *, max_tokens: int | None = 2048) -> None:
        self._llm = llm_client
        self._llm_resolver = llm_resolver or make_task_resolver(llm_client)
        self._max_tokens = (None if max_tokens is None or int(max_tokens) <= 0
                            else max(200, int(max_tokens)))

    async def run(self, task: dict[str, Any],
                  emit: Callable[[dict[str, Any]], Awaitable[None]] | None = None) -> dict[str, Any]:
        snapshot = ((task.get("input") or {}).get("snapshot") or {})
        currencies = snapshot.get("currencies") or []
        if not isinstance(currencies, list) or not currencies:
            return self._error("EMPTY_SNAPSHOT", "持仓快照为空，无法体检")

        try:
            resolved = await self._llm_resolver(task)
        except ByokProfileError as exc:
            return self._error(exc.code, str(exc))
        llm = resolved.client

        await self._emit(emit, 1, "normalize", "校验快照", {"currencies": len(currencies)})
        analysis = self._analyse(currencies)
        await self._emit(emit, 2, "concentration", "集中度分析", analysis["concentration"])
        await self._emit(emit, 3, "currency", "币种暴露", analysis["currency"])
        await self._emit(emit, 4, "ladder", "档位偏离", analysis["ladder"])
        await self._emit(emit, 5, "discipline", "纪律提醒", {"flags": analysis["flags"]})
        report = self._compose(snapshot, analysis)
        usage = {"promptTokens": 0, "completionTokens": 0}
        focus_note = str((task.get("input") or {}).get("note") or "").strip()
        narrative, usage = await self._narrative(snapshot, analysis, usage,
                                                 task.get("deadlineEpochMs"), llm,
                                                 focus_note=focus_note)
        if narrative:
            report += "\n\n## 七、AI 解读\n\n" + narrative
        await self._emit(emit, 6, "compose", "生成报告", {"chars": len(report)})
        return {
            "status": "DONE",
            "progress": {"current": 6, "total": 6, "text": "体检完成"},
            "result": {
                "reportMarkdown": report,
                "snapshot": snapshot,
                "modelName": ENGINE_NAME,
                "promptVersion": PROMPT_VERSION,
            },
            "usage": usage,
        }

    async def _emit(self, emit: Callable[[dict[str, Any]], Awaitable[None]] | None,
                    step_no: int, step_key: str, text: str, output: dict[str, Any]) -> None:
        if emit is None:
            return
        await emit({
            "status": "RUNNING",
            "progress": {"current": step_no, "total": 6, "text": text},
            "step": {
                "stepNo": step_no,
                "stepKey": step_key,
                "status": "DONE",
                "output": output,
            },
        })

    def _analyse(self, currencies: list[dict[str, Any]]) -> dict[str, Any]:
        concentration: dict[str, Any] = {}
        currency_rows: list[dict[str, Any]] = []
        ladder_rows: list[dict[str, Any]] = []
        flags: list[str] = []

        for block in currencies:
            currency = block.get("currency", "?")
            market_value = _number(block.get("marketValue"))
            cash = _number(block.get("cash")) or 0.0
            holdings = block.get("holdings") or []
            quote_missing = bool(block.get("quoteMissing"))
            total_assets = (cash + market_value) if (not quote_missing and market_value is not None) else None
            equity_pct = (round(market_value / total_assets * 100, 2)
                          if (total_assets is not None and total_assets > 0 and market_value is not None)
                          else None)
            cash_pct = (round(cash / total_assets * 100, 2)
                        if (total_assets is not None and total_assets > 0)
                        else None)

            if quote_missing or market_value is None or market_value <= 0:
                concentration[currency] = {
                    "available": False,
                    "reason": "行情缺失，市值不可用" if quote_missing else "市值不可用",
                }
            else:
                weights = []
                for holding in holdings:
                    value = _number(holding.get("marketValue"))
                    if value is not None and value > 0:
                        weights.append((holding.get("stockName") or holding.get("secid"), value / market_value * 100))
                weights.sort(key=lambda item: item[1], reverse=True)
                top1 = weights[0][1] if weights else 0.0
                top5 = sum(item[1] for item in weights[:5])
                hhi = sum(item[1] ** 2 for item in weights)
                top1_assets_pct = (round(top1 * equity_pct / 100, 2)
                                   if equity_pct is not None else None)
                concentration[currency] = {
                    "available": True,
                    "top1Pct": round(top1, 2),
                    "top5Pct": round(top5, 2),
                    "hhi": round(hhi, 2),
                    "top1Name": weights[0][0] if weights else None,
                    "top1TotalAssetsPct": top1_assets_pct,
                    "equityPct": equity_pct,
                    "cashPct": cash_pct,
                    "level": "高度集中" if top1 > 50 else ("较集中" if top1 > 30 else "相对分散"),
                }
                if top1 > 50:
                    if equity_pct is not None and equity_pct < 30:
                        flags.append(
                            f"{currency} 股票内单一持仓占比 {top1:.2f}%，但当前股票仓位仅 {equity_pct:.2f}%"
                            f"（占总资产 {top1_assets_pct:.2f}%），保留了 {cash_pct:.2f}% 现金缓冲。"
                        )
                    else:
                        flags.append(f"{currency} 单一持仓占比 {top1:.2f}%，集中度偏高。")
                elif top1 > 30:
                    flags.append(f"{currency} 第一大持仓占比 {top1:.2f}%，建议关注集中度。")

            currency_rows.append({
                "currency": currency,
                "cash": cash,
                "marketValue": None if quote_missing else market_value,
                "totalAssets": total_assets,
                "equityPct": equity_pct,
                "cashPct": cash_pct,
                "quoteMissing": quote_missing,
            })
            for holding in holdings:
                price = _number(holding.get("price"))
                buy1 = _number(holding.get("buy1"))
                sell1 = _number(holding.get("sell1"))
                if price is None:
                    flags.append(f"{holding.get('stockName')} 现价缺失，档位偏离无法计算。")
                    continue
                row = {
                    "stockName": holding.get("stockName"),
                    "currency": currency,
                    "price": price,
                    "distanceToBuy1Pct": _number(holding.get("distanceToBuy1Pct")),
                    "distanceToSell1Pct": _number(holding.get("distanceToSell1Pct")),
                }
                if buy1 is not None and price <= buy1:
                    row["zone"] = "买入区"
                elif sell1 is not None and price >= sell1:
                    row["zone"] = "卖出区"
                else:
                    row["zone"] = "等待区"
                ladder_rows.append(row)
                if row["zone"] == "买入区":
                    flags.append(f"{holding.get('stockName')} 已进入买入区，请按既定纪律复核。")
                elif row["zone"] == "卖出区":
                    flags.append(f"{holding.get('stockName')} 已进入卖出区，请按既定纪律复核。")

        # 分币种独立统计总资产、股票仓位与现金缓冲，严禁跨币种 1:1 混算
        currency_exposure = []
        for row in currency_rows:
            currency_exposure.append({
                "currency": row["currency"],
                "cash": round(row["cash"], 2),
                "marketValue": row["marketValue"],
                "totalAssets": round(row["totalAssets"], 2) if row["totalAssets"] is not None else None,
                "equityPct": row["equityPct"],
                "cashPct": row["cashPct"],
                "quoteMissing": row["quoteMissing"],
            })

        if not flags:
            flags.append("未发现显著集中度或档位偏离风险，请继续按既定纪律执行。")
        return {
            "concentration": concentration,
            "currency": {"exposure": currency_exposure},
            "ladder": {"rows": ladder_rows},
            "flags": flags,
        }

    def _compose(self, snapshot: dict[str, Any], analysis: dict[str, Any]) -> str:
        lines = ["# 持仓体检报告", "",
                 f"生成时间：{_format_generated_at(snapshot.get('generatedAt'))}", ""]
        if snapshot.get("quotesAsOf"):
            lines.append(f"行情时点：{_format_generated_at(snapshot.get('quotesAsOf'))}")
            lines.append("")
        lines += [
                 "> 分币种独立分析，不做汇率折算；本报告不输出任何买卖目标价。", "",
                 "## 一、组合概览", "",
                 "| 币种 | 现金 | 持仓市值 | 总资产 | 股票仓位 / 现金占比 | 集中度 |",
                 "| --- | ---: | ---: | ---: | ---: | --- |"]
        exposure = {row["currency"]: row for row in analysis["currency"]["exposure"]}
        for currency, item in analysis["concentration"].items():
            row = exposure.get(currency, {})
            market_value = "缺失" if row.get("marketValue") is None else f"{row.get('marketValue'):,.2f}"
            total_assets = "缺失" if row.get("totalAssets") is None else f"{row.get('totalAssets'):,.2f}"
            ratio = (f"{row['equityPct']:.2f}% / {row['cashPct']:.2f}%"
                     if row.get("equityPct") is not None and row.get("cashPct") is not None else "—")
            level = item.get("level") if item.get("available") else item.get("reason", "不可用")
            lines.append(
                f"| {currency} | {row.get('cash', 0):,.2f} | {market_value} | {total_assets} | {ratio} | {level} |"
            )

        lines += ["", "## 二、集中度", ""]
        for currency, item in analysis["concentration"].items():
            if not item.get("available"):
                lines.append(f"- {currency}：{item.get('reason')}，集中度不计算。")
            else:
                asset_note = (f"，占含现金总资产 {item['top1TotalAssetsPct']:.2f}%"
                              if item.get("top1TotalAssetsPct") is not None else "")
                lines.append(
                    f"- {currency}：股票内 Top1 {item['top1Pct']:.2f}%"
                    f"（{item.get('top1Name') or '—'}{asset_note}），Top5 {item['top5Pct']:.2f}%，"
                    f"HHI {round(item['hhi']):,}，判定为{item['level']}。"
                )

        lines += ["", "## 三、币种暴露", ""]
        for row in analysis["currency"]["exposure"]:
            if row.get("totalAssets") is None:
                lines.append(f"- {row['currency']}：现金 {row['cash']:,.2f}，持仓市值缺失，股票/现金占比暂不计算。")
            else:
                lines.append(
                    f"- {row['currency']}：可用现金 {row['cash']:,.2f}（占比 {row['cashPct']:.2f}%），"
                    f"持仓市值 {row['marketValue']:,.2f}（股票仓位 {row['equityPct']:.2f}%），"
                    f"分币种总资产 {row['totalAssets']:,.2f}。"
                )

        lines += ["", "## 四、档位偏离", ""]
        if analysis["ladder"]["rows"]:
            for row in analysis["ladder"]["rows"]:
                lines.append(
                    f"- {row['stockName']}（{row['currency']}）：{row['zone']}，"
                    f"距买1 {_pct(row['distanceToBuy1Pct'])}，距卖1 {_pct(row['distanceToSell1Pct'])}。"
                )
        else:
            lines.append("- 无可计算的档位偏离。")

        lines += ["", "## 五、纪律提醒", ""]
        for flag in analysis["flags"]:
            lines.append(f"- {flag}")

        lines += ["", "## 六、数据边界", "",
                  "- 行情缺失时，市值、集中度与币种占比按“缺失”处理，不做补零或估算。",
                  "- 所有比例均为展示口径，不构成投资建议；买卖档位以用户自身配置为准。"]
        return "\n".join(lines)

    async def _narrative(self, snapshot: dict[str, Any], analysis: dict[str, Any],
                         usage: dict[str, int],
                         deadline_epoch_ms: int | None = None,
                         llm: Any | None = None,
                         *,
                         focus_note: str = "") -> tuple[str | None, dict[str, int]]:
        if llm is None:
            return None, usage
        facts: dict[str, Any] = {
            "concentration": analysis["concentration"],
            "currency": analysis["currency"],
            "ladder": analysis["ladder"],
            "flags": analysis["flags"],
        }
        cleaned_focus = (focus_note or "").strip()
        if cleaned_focus:
            facts["用户重点关注"] = cleaned_focus
        messages = [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": f"持仓分析事实：{facts}\n请给出结构清晰、论据充分的分析要点。"},
        ]
        try:
            response = await bind_llm_route(llm, "fast").chat(messages, streaming=False, web_search=False,
                                      thinking=False, disable_thinking=True,
                                      max_tokens=self._max_tokens,
                                      deadline_epoch_ms=deadline_epoch_ms)
        except LLMError:
            return None, usage
        except Exception:
            return None, usage
        content = (response.content or "").strip()
        if not content or contains_forbidden_price_tier(content):
            return None, usage
        return content, {
            "promptTokens": usage.get("promptTokens", 0) + int(response.prompt_tokens or 0),
            "completionTokens": usage.get("completionTokens", 0) + int(response.completion_tokens or 0),
        }

    def _error(self, code: str, message: str) -> dict[str, Any]:
        return {
            "status": "ERROR",
            "progress": {"current": 0, "total": 6, "text": "体检失败"},
            "error": {"code": code, "message": message},
        }


def _number(value: Any) -> float | None:
    if value is None or value == "":
        return None
    try:
        return float(value)
    except (TypeError, ValueError):
        return None


def _pct(value: float | None) -> str:
    if value is None:
        return "—"
    return f"{value:+.2f}%"


def _format_generated_at(raw: Any) -> str:
    text = str(raw or "").strip()
    if not text:
        return "—"
    match = re.match(r"^(\d{4})[-/](\d{2})[-/](\d{2})[T ](\d{2}:\d{2})", text)
    if match:
        return f"{match.group(1)}/{match.group(2)}/{match.group(3)} {match.group(4)}"
    return text
