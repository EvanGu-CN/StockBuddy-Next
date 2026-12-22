-- ============================================================
-- V27: 示例积分流水时间线与文案修复（P1-02 续）
--
-- 仅在演示/示例流水上执行幂等修复，不触碰真实用户流水：
-- 1) 去掉工程词“幂等”，统一为用户可读表述；
-- 2) 让“首次开通 7 天积分周期”早于该账号所有示例流水，
--    避免出现“退款早于开户”的时间倒挂。
-- ============================================================

UPDATE ai_point_ledger
SET detail = '【示例数据】证据不足未生成回答，已退回 1 积分'
WHERE detail LIKE '%示例数据%'
  AND detail LIKE '%证据不足%';

UPDATE ai_point_ledger
SET detail = REPLACE(detail, '幂等', '')
WHERE detail LIKE '%示例数据%'
  AND detail LIKE '%幂等%';

-- 每个账号示例流水的最早时间，供开户流水回填使用
CREATE TABLE tmp_demo_ledger_earliest AS
SELECT user_id AS uid, MIN(created_at) AS earliest_at
FROM ai_point_ledger
WHERE action <> 'WEEKLY_GRANT'
  AND (detail LIKE '%示例数据%' OR idempotency_key LIKE '%demo%')
GROUP BY user_id;

UPDATE ai_point_ledger
SET created_at = TIMESTAMPADD(MINUTE, -10,
        (SELECT t.earliest_at FROM tmp_demo_ledger_earliest t
          WHERE t.uid = ai_point_ledger.user_id))
WHERE action = 'WEEKLY_GRANT'
  AND EXISTS (SELECT 1 FROM tmp_demo_ledger_earliest t
               WHERE t.uid = ai_point_ledger.user_id
                 AND ai_point_ledger.created_at >= t.earliest_at);

DROP TABLE tmp_demo_ledger_earliest;
