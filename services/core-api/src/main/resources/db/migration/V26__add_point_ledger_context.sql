-- ============================================================
-- V26: 积分流水上下文（P1-11）
--
-- 记录功能、标的、会话/任务关联，供积分流水直接展示并跳转对账；
-- 历史流水保持 NULL，不伪造关联链接。
-- ============================================================

ALTER TABLE ai_point_ledger
    ADD COLUMN feature VARCHAR(32) DEFAULT NULL COMMENT '功能：问段永平 / AI 估值 / 深度研报 等';
ALTER TABLE ai_point_ledger
    ADD COLUMN stock_name VARCHAR(80) DEFAULT NULL COMMENT '标的名称';
ALTER TABLE ai_point_ledger
    ADD COLUMN market VARCHAR(16) DEFAULT NULL COMMENT 'A_SHARE / HK_STOCK';
ALTER TABLE ai_point_ledger
    ADD COLUMN secid VARCHAR(20) DEFAULT NULL COMMENT '内部 secid';
ALTER TABLE ai_point_ledger
    ADD COLUMN conversation_id BIGINT DEFAULT NULL COMMENT '问段永平会话 ID';
ALTER TABLE ai_point_ledger
    ADD COLUMN task_id VARCHAR(80) DEFAULT NULL COMMENT '任务中心 ID（batchId / jobId）';
ALTER TABLE ai_point_ledger
    ADD COLUMN context_title VARCHAR(200) DEFAULT NULL COMMENT '会话标题摘要或任务名称';
