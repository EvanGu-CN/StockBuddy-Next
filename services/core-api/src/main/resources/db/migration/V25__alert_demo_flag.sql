-- ============================================================
-- V25: 示例提醒隔离标记（P1-02）
--
-- 示例/演示提醒不参与“今日提醒”实时列表、未读计数与铃铛红点；
-- 历史种子数据按 event_key / 标题前缀幂等回填并归档。
-- ============================================================

ALTER TABLE alerts
    ADD COLUMN is_demo TINYINT(1) NOT NULL DEFAULT 0 COMMENT '示例/演示提醒标记，不参与未读统计';

UPDATE alerts
SET is_demo = 1
WHERE event_key LIKE 'demo:%'
   OR title LIKE '【示例%'
   OR title LIKE '示例数据%'
   OR title LIKE '%示例数据%';

UPDATE alerts
SET read_at = COALESCE(read_at, created_at)
WHERE is_demo = 1
  AND read_at IS NULL;
