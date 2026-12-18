# 真实模型（LIVE）离线评测 A/B 对比基线

> 本文记录使用 `python -m eval.run_eval --live --limit 10 --no-db` 对真实大模型接口（`deepseek-v4-1-flash-261214`）进行的对照实测。
> 数据集来自 `services/ai-engine/eval/cases_30.json` 均衡抽取的 10 只标的（4 只 A 股正常用例 + 4 只港股正常用例 + 2 只无证据拒答用例 `force_failure=true`）。

---

## 1. 两组策略配置差异

| 维度 | `baseline`（基线对照组） | `two_stage`（生产配置） |
| --- | --- | --- |
| 证据结构 | 仅 1 条无年份/无 PE 口径的粗糙摘要（`OTHER`，`top_k=1`） | 官方财报切片（`ANNUAL_REPORT`，含报告期、币种、毛利率、可比 PE 与参考中枢）+ 混合检索重排 |
| 拒答测试 | `force_failure` 用例传入空证据 `[]`（禁联网） | `force_failure` 用例传入空证据 `[]`（禁联网） |
| Stage 2 修复上限 | `max_repairs = 0`（关闭错因自修复） | `max_repairs = 2`（契约失败带错因自动修复） |
| 确定性护栏 | 相同（`parse_stage2_json` `Decimal` 复算 + 违禁字段拦截） | 相同（`parse_stage2_json` `Decimal` 复算 + 违禁字段拦截） |

---

## 2. 真实模型实测结果对比（2026-12-18）

| 指标 | `baseline` | `two_stage` | 变化 / 归因 |
| --- | --- | --- | --- |
| 模型 | `deepseek-v4-1-flash-261214` | `deepseek-v4-1-flash-261214` | 同一模型、同日实测 |
| 样本数 | 10（正常 8 + 拒答 2） | 10（正常 8 + 拒答 2） | `select_cases` 均衡抽样 |
| **应成功用例成功率** | **75.0%**（6/8） | **87.5%**（7/8） | **+12.5 pct** |
| **拒答正确率** | **100.0%**（2/2） | **100.0%**（2/2） | 空证据下均诚实输出 `EVIDENCE_INSUFFICIENT` |
| **误拒率** | **25.0%**（2/8） | **12.5%**（1/8） | **-12.5 pct**（腾讯控股、中国平安不再误拒） |
| **契约校验通过率** | **100.0%**（6/6） | **100.0%**（7/7） | 严格遵守 `bear <= base <= bull` 与概率和 100 |
| **研究 / 估值引用覆盖率** | 100.0% / 100.0% | 100.0% / 100.0% | — |
| 平均修复次数 | 0.0 | 0.0 | 提示词约束下首轮即通过 JSON 契约 |
| 平均延迟（含真实网络） | 6,980 ms | 6,645 ms | 批并发 3 路总耗时约 27 秒 |
| 平均 Token（Prompt / Completion） | 781（503 / 278） | 1,060（663 / 397） | 证据丰富带来 +279 tokens/case |
| 退款率（失败触发幂等退款） | 40.0%（4/10） | 30.0%（3/10） | 2 例预期拒答 + 误拒案例均触发退款 |

原始明细报告：
- Baseline：[eval-20261218-103942-live-baseline.md](../services/ai-engine/eval/reports/eval-20261218-103942-live-baseline.md)
- Two-Stage：[eval-20261218-104048-live-two_stage.md](../services/ai-engine/eval/reports/eval-20261218-104048-live-two_stage.md)

---

## 3. 坏 Case 归因与优化方向

1. **为什么 `baseline` 出现 2 例误拒且部分估值退化为 `1.0`**：
   - `baseline` 仅提供营收与毛利率，缺少报告期、可比估值倍数与每股中枢参考，导致模型对「腾讯控股」「中国平安」保守拒答；在「贵州茅台」「阿里巴巴-W」「美团-W」「小米集团-W」上虽给出合法 JSON，但加权估值退化为 `1.0` 这类最小正数占位值。
2. **为什么 `two_stage` 仍有 1 例误拒（`1.600036 招商银行`）**：
   - 商业银行估值高度依赖 **PB、ROE、净息差与不良/拨备率**；在仅提供营业收入、毛利率和 PE 的统一结构化模板下，模型认为银行缺少关键资产质量指标而主动输出 `EVIDENCE_INSUFFICIENT`。这反过来验证了防幻觉拒答机制真实有效，也指明了后续优化方向：**按行业（如银行/保险 vs 消费/科技）定制 Stage 1 取证特征模板**。

---

## 4. 复跑命令

```powershell
$env:PYTHONPATH = "services/ai-engine"
.\services\ai-engine\.venv\Scripts\python.exe -m eval.run_eval --live --limit 10 --strategy baseline --no-db
.\services\ai-engine\.venv\Scripts\python.exe -m eval.run_eval --live --limit 10 --strategy two_stage --no-db
```
