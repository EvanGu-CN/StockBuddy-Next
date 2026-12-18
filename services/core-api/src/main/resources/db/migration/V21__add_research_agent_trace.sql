-- ============================================================
-- V21: 多 Agent 协作 trace（N-03 增强）
--
--   * 记录 3 个 Worker + 1 个仲裁 Agent 的轮数、工具、token、耗时、
--     引用与仲裁结果，供报告详情页回放；
--   * 只读展示字段，不参与扣费、退款或档位判定。
-- ============================================================

ALTER TABLE research_reports
    ADD COLUMN agent_trace_json TEXT DEFAULT NULL;
