-- ============================================================
-- V12: 提醒域（I-01 价格档位提醒）
--
--   * alerts            统一提醒收件箱（唯一键 user_id + event_key 幂等）
--   * stock_alert_states 单只自选的 visitTier / dayCap 状态机
--   * user_alert_settings 价格提醒开关、接近预警阈值与静音标的
-- ============================================================

CREATE TABLE alerts (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id       BIGINT       NOT NULL,
    stock_id      BIGINT       DEFAULT NULL,
    stock_name    VARCHAR(80)  NOT NULL,
    market        ENUM('A_SHARE', 'HK_STOCK') NOT NULL,
    secid         VARCHAR(20)  NOT NULL,
    category      ENUM('PRICE', 'NEAR_PRICE', 'FINANCE', 'EVENT', 'CALENDAR', 'INDEX') NOT NULL,
    severity      ENUM('INFO', 'WARNING', 'CRITICAL') NOT NULL DEFAULT 'INFO',
    event_key     VARCHAR(160) NOT NULL COMMENT 'price:{stockId}:{side}:{tier}:{date} 等幂等键',
    title         VARCHAR(200) NOT NULL,
    summary       VARCHAR(500) DEFAULT NULL,
    target_url    VARCHAR(255) DEFAULT NULL,
    trigger_value DECIMAL(12,3) DEFAULT NULL,
    current_value DECIMAL(12,3) DEFAULT NULL,
    read_at       DATETIME     DEFAULT NULL,
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_alert_user_event (user_id, event_key),
    KEY idx_alert_user_read_created (user_id, read_at, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE stock_alert_states (
    user_id                 BIGINT       NOT NULL,
    stock_id                BIGINT       NOT NULL,
    buy_tier                TINYINT      NOT NULL DEFAULT 0 COMMENT '本轮已提醒的最深买档',
    sell_tier               TINYINT      NOT NULL DEFAULT 0 COMMENT '本轮已提醒的最深卖档',
    buy_notified_tier       TINYINT      NOT NULL DEFAULT 0 COMMENT '当日已提醒的最深买档',
    sell_notified_tier      TINYINT      NOT NULL DEFAULT 0 COMMENT '当日已提醒的最深卖档',
    buy_notified_date       DATE         DEFAULT NULL,
    sell_notified_date      DATE         DEFAULT NULL,
    near_buy_notified_date  DATE         DEFAULT NULL,
    near_sell_notified_date DATE         DEFAULT NULL,
    last_price              DECIMAL(12,3) DEFAULT NULL,
    updated_at              DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, stock_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE user_alert_settings (
    user_id             BIGINT       PRIMARY KEY,
    price_enabled       TINYINT(1)   NOT NULL DEFAULT 1,
    near_trigger_enabled TINYINT(1)  NOT NULL DEFAULT 1,
    near_trigger_pct    DECIMAL(5,2) NOT NULL DEFAULT 1.00 COMMENT '接近预警百分比，1.00=1%',
    muted_stock_ids     JSON         DEFAULT NULL,
    updated_at          DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
