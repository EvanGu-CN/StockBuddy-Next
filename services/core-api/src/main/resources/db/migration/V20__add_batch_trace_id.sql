-- ============================================================
-- V20: 批次 trace id（O-04）
--
--   * 建批次时把当前请求的 trace id 固化到 ai_batches，任务中心可直接展示；
--   * 派发消息也携带同一个 traceId，Python 回传的事件继续带上，
--     这样 Java 日志、Kafka 消息、Python 日志与前端任务详情可以串成一条链路；
--   * 历史批次该列为 NULL，不做回填（不伪造历史 trace）。
-- ============================================================

ALTER TABLE ai_batches ADD COLUMN trace_id VARCHAR(64) DEFAULT NULL;
