-- ============================================================
-- V9: 用户档位/空间设置 + 参考分档系统默认参数（F-05）
--
-- 设计要点（第 5.2 节 V5 设置表 / 第 7.3 节 / 附录 A）：
--   * 四张 typed 设置表都是「用户 + 单行」结构，主键即 user_id；
--   * user_settings 用 (user_id, setting_key) 联合主键存工作区偏好；
--   * 参考分档的算法参数写入 system_settings，键名与附录 A 完全一致，
--     缺行时 Java 侧仍按同一默认值兜底。
-- ============================================================

CREATE TABLE user_price_level_settings (
    user_id     BIGINT   PRIMARY KEY,
    buy_levels  TINYINT  NOT NULL DEFAULT 4 COMMENT '启用买档数 1..5',
    sell_levels TINYINT  NOT NULL DEFAULT 3 COMMENT '启用卖档数 1..5',
    updated_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE user_trading_space_settings (
    user_id     BIGINT       PRIMARY KEY,
    threshold_1 DECIMAL(6,1) NOT NULL DEFAULT 20.0 COMMENT '空间不足上限',
    threshold_2 DECIMAL(6,1) NOT NULL DEFAULT 30.0 COMMENT '空间合理上限',
    threshold_3 DECIMAL(6,1) NOT NULL DEFAULT 50.0 COMMENT '空间充足上限',
    updated_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE user_price_ladder_auto_settings (
    user_id    BIGINT       PRIMARY KEY,
    enabled    TINYINT      NOT NULL DEFAULT 1 COMMENT '1=估值完成后自动带出参考档位',
    mode       VARCHAR(16)  NOT NULL DEFAULT 'AUTO' COMMENT 'AUTO=几何推导 FIXED=固定步长',
    step_pct   DECIMAL(5,2) NOT NULL DEFAULT 3.00 COMMENT 'FIXED 模式步长百分比',
    updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE user_settings (
    user_id     BIGINT      NOT NULL,
    setting_key VARCHAR(64) NOT NULL,
    value_json  TEXT        NOT NULL COMMENT 'JSON 标量或对象，仅在应用层解析',
    updated_at  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, setting_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 参考分档系统默认参数（附录 A），缺行时 Java 侧使用同一默认值
INSERT INTO system_settings (setting_key, setting_value) VALUES ('valuation.ladderStaleDays', '90');
INSERT INTO system_settings (setting_key, setting_value) VALUES ('valuation.ladderMarginPct', '10');
INSERT INTO system_settings (setting_key, setting_value) VALUES ('valuation.ladderMinGapPct', '2');
INSERT INTO system_settings (setting_key, setting_value) VALUES ('valuation.ladderMaxSpread', '6');
INSERT INTO system_settings (setting_key, setting_value) VALUES ('valuation.uncertaintyExtra.low', '0');
INSERT INTO system_settings (setting_key, setting_value) VALUES ('valuation.uncertaintyExtra.medium', '3');
INSERT INTO system_settings (setting_key, setting_value) VALUES ('valuation.uncertaintyExtra.high', '5');
INSERT INTO system_settings (setting_key, setting_value) VALUES ('valuation.allowHighUncertainty', '1');
