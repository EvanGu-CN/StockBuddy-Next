-- ============================================================
-- V8: 自选域 — 回收站、彻底删除与「活跃唯一键」(F-02)
--
-- 设计要点（第 5.1 / 5.2 节）：
--   * 软删除三件套 deleted + deleted_at + active_flag；
--   * 活跃记录 active_flag = 1，回收站记录 active_flag = NULL；
--   * MySQL 8 与 H2 的唯一索引都允许多个 NULL 并存，因此同一
--     (user_id, market, secid) 可以同时存在多条回收站记录，
--     但活跃记录永远唯一 —— 彻底避免旧 uk 在多次软删时冲突；
--   * 禁止使用 H2 不兼容的 GENERATED ALWAYS ... IF(...) 生成列。
-- ============================================================

ALTER TABLE stocks ADD COLUMN deleted_at DATETIME NULL;
ALTER TABLE stocks ADD COLUMN active_flag TINYINT DEFAULT 1 COMMENT '1=活跃 NULL=已软删';

-- 先按既有 deleted 标记回填：活跃 -> 1，回收站 -> NULL
UPDATE stocks SET active_flag = CASE WHEN deleted = 1 THEN NULL ELSE 1 END;

-- 回收站行的删除时间回填（历史软删行没有独立时间戳时退化为 updated_at）
UPDATE stocks SET deleted_at = updated_at WHERE deleted = 1 AND deleted_at IS NULL;

-- 旧唯一键把 deleted 也算进唯一性，导致同一标的只能留一条回收站记录
ALTER TABLE stocks DROP INDEX uk_user_market_secid;

-- 新唯一键：活跃记录唯一（active_flag = 1），回收站记录（NULL）可重复
ALTER TABLE stocks ADD UNIQUE KEY uk_user_market_secid_active (user_id, market, secid, active_flag);
