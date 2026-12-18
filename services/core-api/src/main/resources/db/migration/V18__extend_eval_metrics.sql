-- ============================================================
-- V18: 离线 Eval 指标扩展（O-03）
--
--   * 成功率之外，新增拒答正确率、契约校验通过率、估值证据引用覆盖率、
--     误拒率与平均 total tokens；
--   * 显式列而不是只塞 summary_json：前端历史对比按列读取，旧运行保持 NULL；
--   * 评测仍只写 ai_eval_*，不触碰任何用户自选/档位/持仓数据。
-- ============================================================

ALTER TABLE ai_eval_runs ADD COLUMN refused_cases INT NOT NULL DEFAULT 0;
ALTER TABLE ai_eval_runs ADD COLUMN expected_refusal_cases INT NOT NULL DEFAULT 0;
ALTER TABLE ai_eval_runs ADD COLUMN refusal_accuracy DECIMAL(5,2) DEFAULT NULL;
ALTER TABLE ai_eval_runs ADD COLUMN false_refusal_rate DECIMAL(5,2) DEFAULT NULL;
ALTER TABLE ai_eval_runs ADD COLUMN contract_pass_rate DECIMAL(5,2) DEFAULT NULL;
ALTER TABLE ai_eval_runs ADD COLUMN valuation_citation_coverage DECIMAL(5,2) DEFAULT NULL;
ALTER TABLE ai_eval_runs ADD COLUMN avg_total_tokens INT DEFAULT NULL;
